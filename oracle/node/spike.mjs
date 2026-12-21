// Replays the Chicory spike (SpikeRun) on Node/V8 with the same patched module, the same imports and the same
// call sequence, and writes the same files, so that the two runtimes can be compared byte for byte.
//
// Usage: node oracle/node/spike.mjs <patched.wasm> <prefix> <smpl request> <encoder size>
// Reads <prefix>.input.s16 (written by the Java run) and writes <prefix>.node.packets and <prefix>.node.pcm.s16.
// The module is the patched one (atomics stripped, memory not shared); it is never committed.

import { readFileSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";

const [wasmPath, prefix, smplArg, encSizeArg] = process.argv.slice(2);
const SMPL = Number(smplArg);
const ENC_SIZE = Number(encSizeArg);
// Experiment knobs (defaults are the spike's): MLOW_BITRATE, MLOW_FRAME (samples per packet), MLOW_ENC_SMPL and
// MLOW_DEC_SMPL (0 turns SMPL off), MLOW_DECODE_FILE (decode that packet file instead of the encoder's output).
const env = process.env;
const RATE = 16000, BITRATE = Number(env.MLOW_BITRATE || 16000), FRAME = Number(env.MLOW_FRAME || 960);
const ENC_SMPL = env.MLOW_ENC_SMPL !== "0", DEC_SMPL = env.MLOW_DEC_SMPL !== "0";
let PACKETS = Math.floor(110 * 960 / FRAME);

class CxxException extends Error {}
class Trap extends Error {}

let exports, memory, table;
let clock = 0;
const calls = {};
const embind = [];
let log = "";

const u8 = () => new Uint8Array(memory.buffer);
const dv = () => new DataView(memory.buffer);
const cString = (p) => { const b = u8(); let e = p; while (b[e]) e++; return Buffer.from(b.subarray(p, e)).toString("utf8"); };

const handlers = {
  "env.abort": () => { throw new Trap("abort()"); },
  "env.__assert_fail": (a, f, l) => { throw new Trap(`assertion failed: ${cString(a)} at ${cString(f)}:${l}`); },
  "env.__cxa_throw": (p) => { throw new CxxException(`C++ exception at ${p}`); },
  "env.emscripten_get_now": () => (clock += 0.001),
  "env.emscripten_date_now": () => (clock += 0.001),
  "env._emscripten_get_now_is_monotonic": () => 1,
  "env.emscripten_num_logical_cores": () => 1,
  "env.emscripten_get_heap_max": () => 2147483648 | 0,
  "env.emscripten_resize_heap": (req) => {
    const pages = Math.ceil((req >>> 0) / 65536) - memory.buffer.byteLength / 65536;
    if (pages <= 0) return 1;
    try { memory.grow(pages); return 1; } catch { return 0; }
  },
  "env.__emscripten_init_main_thread_js": (tb) => {
    exports._emscripten_thread_init(tb, 1, 1, 1, 65536, 0);
    exports._emscripten_tls_init();
  },
  "env._emscripten_thread_mailbox_await": () => {},
  "env._emscripten_thread_set_strongref": () => {},
  "env._emscripten_notify_mailbox_postmessage": () => {},
  "env.emscripten_check_blocking_allowed": () => {},
  "env.emscripten_runtime_keepalive_push": () => {},
  "env.emscripten_runtime_keepalive_pop": () => {},
  "env._emval_incref": () => {},
  "env._emval_decref": () => {},
  "wasi_snapshot_preview1.environ_sizes_get": (pc, ps) => { dv().setInt32(pc, 0, true); dv().setInt32(ps, 0, true); return 0; },
  "wasi_snapshot_preview1.environ_get": () => 0,
  "wasi_snapshot_preview1.fd_write": (fd, iov, n, pnum) => {
    let total = 0;
    for (let i = 0; i < n; i++) {
      const base = dv().getInt32(iov + 8 * i, true), len = dv().getInt32(iov + 8 * i + 4, true);
      log += Buffer.from(u8().subarray(base, base + len)).toString("utf8");
      total += len;
    }
    dv().setInt32(pnum, total, true);
    return 0;
  },
  "env.emscripten_console_error": (p) => { log += `[console.error] ${cString(p)}\n`; },
  "env.loggingCallback_js_sync": (lvl, p) => { log += `[log ${lvl}] ${cString(p)}\n`; },
};

function resolve(module, name) {
  const key = `${module}.${name}`;
  let h = handlers[key];
  if (!h && name.startsWith("invoke_")) {
    h = (index, ...args) => {
      const sp = exports.emscripten_stack_get_current();
      try {
        return table.get(index)(...args);
      } catch (e) {
        if (!(e instanceof CxxException)) throw e;
        exports.stackRestore(sp);
        exports.setThrew(1, 0);
        return name.startsWith("invoke_v") ? undefined : (name.startsWith("invoke_j") ? 0n : 0);
      }
    };
  }
  if (!h && name.startsWith("_embind_register")) h = () => { embind.push(name); };
  return (...args) => {
    calls[key] = (calls[key] || 0) + 1;
    if (!h) throw new Trap(`unemulated import ${key}`);
    return h(...args);
  };
}

const bytes = readFileSync(wasmPath);
const module = await WebAssembly.compile(bytes);
const imports = {};
for (const imp of WebAssembly.Module.imports(module)) {
  imports[imp.module] ??= {};
  if (imp.kind === "function") imports[imp.module][imp.name] = resolve(imp.module, imp.name);
  else if (imp.kind === "memory") {
    memory = new WebAssembly.Memory({ initial: 160, maximum: 32768 });
    imports[imp.module][imp.name] = memory;
  } else throw new Error(`unexpected import ${imp.module}.${imp.name}`);
}
const t0 = performance.now();
const instance = await WebAssembly.instantiate(module, imports);
exports = instance.exports;
table = exports.__indirect_function_table;
exports.__wasm_call_ctors();
const t1 = performance.now();
console.log(`instantiated and ran the constructors in ${(t1 - t0).toFixed(0)} ms; embind ${embind.length}`);

// Function trace (ModulePatcher's traced functions): pairs of i32 words, entry (index, first argument) and exit
// (index | 0x80000000, result). Dumped to <prefix>.node.trace on exit.
let traceBase = 0;
if (exports.oracle_trace_ptr && process.env.MLOW_TRACE) {
  traceBase = exports.malloc(1 << 22);
  exports.oracle_trace_ptr.value = traceBase;
  exports.oracle_trace_end.value = traceBase + (1 << 22);
}
process.on("exit", () => {
  if (!traceBase) return;
  const end = exports.oracle_trace_ptr.value;
  const lines = [];
  for (let p = traceBase; p < end; p += 8) {
    const id = dv().getUint32(p, true), v = dv().getInt32(p + 4, true);
    lines.push(id & 0x80000000 ? `exit ${id & 0x7fffffff} -> ${v}` : `enter ${id} (${v})`);
  }
  writeFileSync(`${prefix}.node.trace`, lines.join("\n") + "\n");
});

const input = new Int16Array(readFileSync(`${prefix}.input.s16`).buffer.slice(0));
const scratch = exports.malloc(64), pcm = exports.malloc(FRAME * 4), data = exports.malloc(4000), out = exports.malloc(FRAME * 12);
const ctl = (f, st, req, v) => { dv().setInt32(scratch, v, true); return f(st, req, scratch); };
const ctlGet = (f, st, req) => { dv().setInt32(scratch, scratch + 16, true); dv().setInt32(scratch + 16, -12345, true); f(st, req, scratch); return dv().getInt32(scratch + 16, true); };

const tg = performance.now();
exports.oracle_smpl_global_init();
console.log(`SMPL global init ${(performance.now() - tg).toFixed(1)} ms`);
const enc = exports.malloc(ENC_SIZE);
const err = exports.oracle_opus_encoder_init(enc, RATE, 1, 2048);
if (err !== 0) throw new Error(`opus_encoder_init returned ${err}`);
if (ENC_SMPL && ctl(exports.oracle_opus_encoder_ctl, enc, SMPL, 1) !== 0) throw new Error("SMPL request failed");
console.log(`encoder: SMPL request ${SMPL} (get ${SMPL + 1} reads ${ctlGet(exports.oracle_opus_encoder_ctl, enc, SMPL + 1)})`);
// Extra encoder requests for experiments: MLOW_EXTRA_CTL="4028:0,4010:5" (request:value, in order).
for (const pair of (process.env.MLOW_EXTRA_CTL || "").split(",").filter(Boolean)) {
  const [req, val] = pair.split(":").map(Number);
  console.log(`extra request ${req}(${val}) returned ${ctl(exports.oracle_opus_encoder_ctl, enc, req, val)}`);
}
if (ctl(exports.oracle_opus_encoder_ctl, enc, 4002, BITRATE) !== 0) throw new Error("OPUS_SET_BITRATE");
if (ctl(exports.oracle_opus_encoder_ctl, enc, 4016, 1) !== 0) throw new Error("OPUS_SET_DTX");

const packets = [], frames = [];
const t2 = performance.now();
for (let p = 0; p < PACKETS; p++) {
  for (let i = 0; i < FRAME; i++) dv().setInt16(pcm + 2 * i, input[p * FRAME + i], true);
  const n = exports.oracle_opus_encode(enc, pcm, FRAME, data, 4000);
  if (n < 0) throw new Error(`opus_encode returned ${n} at packet ${p}`);
  const f = Buffer.from(u8().slice(data, data + n));
  frames.push(f);
  packets.push(Buffer.from([n & 0xff, n >>> 8]), f);
}
const t3 = performance.now();
const packetBytes = Buffer.concat(packets);
writeFileSync(`${prefix}.node.packets`, packetBytes);

const dec = exports.oracle_opus_decoder_create(RATE, 1, scratch + 32);
if (!dec || dv().getInt32(scratch + 32, true) !== 0) throw new Error("opus_decoder_create failed");
if (DEC_SMPL) console.log(`decoder: SMPL request ${SMPL} returned ${ctl(exports.oracle_opus_decoder_ctl, dec, SMPL, 1)}`);
if (env.MLOW_DECODE_FILE) {
  const d = readFileSync(env.MLOW_DECODE_FILE);
  frames.length = 0;
  for (let p = 0; p < d.length;) { const n = d[p] | (d[p + 1] << 8); frames.push(d.subarray(p + 2, p + 2 + n)); p += 2 + n; }
  PACKETS = frames.length;
}
const decoded = [];
const t4 = performance.now();
for (let p = 0; p < PACKETS; p++) {
  u8().set(frames[p], data);
  const n = exports.oracle_opus_decode(dec, data, frames[p].length, out, 960 * 6, 0);
  if (n <= 0) { console.log(`opus_decode returned ${n} at packet ${p} (TOC 0x${frames[p][0]?.toString(16)})`); continue; }
  decoded.push(Buffer.from(u8().slice(out, out + 2 * n)));
}
const t5 = performance.now();
const pcmBytes = Buffer.concat(decoded);
writeFileSync(`${prefix}.node.pcm.s16`, pcmBytes);
const sha = (b) => createHash("sha256").update(b).digest("hex");
console.log(`encode ${PACKETS} packets ${(t3 - t2).toFixed(1)} ms; decode ${(t5 - t4).toFixed(1)} ms`);
console.log(`packets sha256 ${sha(packetBytes)}, ${packetBytes.length} bytes`);
console.log(`pcm sha256 ${sha(pcmBytes)}, ${pcmBytes.length / 2} samples`);
console.log(`imports called: ${JSON.stringify(calls)}`);
if (log) console.log(`module log:\n${log}`);
