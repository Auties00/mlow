# LPC synthesis and the filter kernels

This document defines the LPC synthesis filter and the small kernels every other decoder stage uses: the noise
generator, the envelope follower, and the first- and second-order FIR and IIR sections. Several kernels are written
in blocks with precomputed coefficients; the block structure changes the rounding, so a bit-exact implementation
follows it as given. All arithmetic is f32; no product and sum is fused.

A kernel's memory holds the end of its previous call; `x[-1]`, `y[-1]` and so on read it.

## LPC synthesis, order 16

Per subframe, with the subframe's filter `a[0..16]` (`lpc.md`) and the excitation `x`:

```
acc  = x[n]
acc  = acc - a[16] * y[n-16]
acc  = acc - a[15] * y[n-15]
...
acc  = acc - a[1] * y[n-1]
y[n] = acc
```

The memory is the last 16 outputs. Within a frame the subframes follow one another on the synthesized signal; the
first subframe of a frame reads the last 16 synthesized samples of the previous frame (before the LPC postfilter
and the output high-pass, which work in place afterwards).

## LPC synthesis, order 4

Used by the high band (`highband.md`) with a filter `a[0..4]`. Pairs of samples are computed with an expansion of the
second sample, then a remaining sample, if any, directly:

```
c1 = -(a2 - a1 * a1);  c2 = -(a3 - a1 * a2);  c3 = -(a4 - a1 * a3);  c4 = a1 * a4
for each pair n, n+1 (while n < length - 1):
    y[n]   = (((x[n] - a4 * y[n-4]) - a3 * y[n-3]) - a2 * y[n-2]) - a1 * y[n-1]
    y[n+1] = (c1 * y[n-1]) + ((c2 * y[n-2]) + ((c3 * y[n-3]) + ((c4 * y[n-4]) + (x[n+1] - a1 * x[n]))))
remaining n:  acc = x[n]; acc = acc - a4 * y[n-4]; ... ; acc = acc - a1 * y[n-1]; y[n] = acc
```

(In the pair, `y[n-1]` and `y[n-2]` in the second line are the values before the pair, the first line's `y[n]`
being folded into the expansion.)

## Noise generator

SILK's linear congruential generator in wrapping 32-bit arithmetic, `s = 196314165 s + 907633515`. A value is
`(float) s * 0x1.bd4d5ep-31`. To fill `length` values:

- while at least four values remain past the block start (`n < length - 3`), one step gives four values: `s`,
  `s << 8`, `s << 16`, `s << 24` (each as a signed 32-bit integer, then scaled);
- the remaining values take one step each.

Every stage that draws noise has its own seed (initially 0) unless its document says it shares one.

## Envelope follower

The envelope `m` of a block `x` with leak `l` and a one-value state `st`, in blocks of four samples (every block
length used is a multiple of four):

```
l2 = l * l;  k = 1 - l2;  kl = l2 * k;  l4 = l2 * l2
p  = st + 0x1.5798eep-27;  p = p * p
for each block of four x0, x1, x2, x3:
    e01  = x0 * x0 + x1 * x1
    m[i] = m[i+1] = sqrtf((k * e01) + (l2 * p))
    p    = (l4 * p) + ((k * (x2 * x2 + x3 * x3)) + (kl * e01))
    m[i+2] = m[i+3] = sqrtf(p)
st = m[length - 1]
```

(`x0 * x0 + x1 * x1` is two rounded products, then their sum.)

## First-order FIR

`y[n] = c0 x[n] + c1 x[n-1]`, memory one input:

```
if c0 == 1:  y[n] = c1 * x[n-1] + x[n]                 for n = 1 .. length-1
else:        y[n] = c0 * x[n];  then y[n] = c1 * x[n-1] + y[n]   for n = 1 .. length-1
y[0] = c0 * x[0] + c1 * x[-1]                          (product, product, sum)
memory = x[length-1]
```

## First-order IIR

`y[n] = x[n] - c1 y[n-1]`, memory one output. With `k1 = -c1`, `k2 = c1 * c1`, `k3 = k2 * k1`, `k4 = k3 * k1`,
`k5 = k4 * k1` and `t` the state, blocks of five while `n < length - 4` (only when `length > 4`):

```
y[n]   = k1 * t + x0
y[n+1] = k2 * t + (x1 + k1 * x0)
y[n+2] = k3 * t + (k2 * x0 + (x2 + k1 * x1))
y[n+3] = k4 * t + (k3 * x0 + (k2 * x1 + (x3 + k1 * x2)))
t      = k5 * t + (k4 * x0 + (k3 * x1 + (k2 * x2 + (x4 + k1 * x3))))
y[n+4] = t
```

with `x0..x4 = x[n..n+4]`; then each remaining sample `t = t * k1 + x[n]`, `y[n] = t`; the memory is `t`.

## Three-tap FIR

`y[n] = c0 x[n] + c1 x[n-1] + c2 x[n-2]`, memory two inputs (`x[-1]`, `x[-2]`), built in passes:

```
if c0 == 1:  y[n] = c1 * x[n-1] + x[n]                          n = 1 .. length-1
else:        y[n] = c0 * x[n];  y[n] = c1 * x[n-1] + y[n]       n = 1 .. length-1
y[n] = c2 * x[n-2] + y[n]                                        n = 2 .. length-1
y[0] = c2 * x[-2] + (c0 * x[0] + c1 * x[-1])
y[1] = c2 * x[-1] + y[1]
memory = (x[length-1], x[length-2])
```

## Second-order IIR

`y[n] = x[n] - a1 y[n-1] - a2 y[n-2]`, memory two outputs `u = y[-1]`, `w = y[-2]`. When `length > 3`, blocks of
four while `n < length - 3`, with

```
k1 = -a1;  k2 = -a2
b2 = a1 * a1;  b3 = b2 * k1
c3 = b3 + ((a1 + a1) * a2)
d3 = c3 * k2
c4 = ((a2 * a2) - (b3 * a1)) + ((b2 * -3) * a2)
e  = a1 * a2
c2 = b2 - a2
d2 = c2 * k2
```

and per block (`x0..x3 = x[n..n+3]`):

```
y2 = (d2 * w) + ((c3 * u) + ((c2 * x0) + ((k1 * x1) + x2)))
y3 = (d3 * w) + ((c4 * u) + ((c3 * x0) + ((c2 * x1) + ((k1 * x2) + x3))))
y[n]   = (k2 * w) + (x0 + (k1 * u))
y[n+1] = (e * w) + ((c2 * u) + (x1 + (k1 * x0)))
y[n+2] = y2;  y[n+3] = y3;  u = y3;  w = y2
```

Each remaining sample: `y[n] = (k2 * y[n-2]) + ((k1 * y[n-1]) + x[n])`. The memory becomes the last two outputs.

## Biquad

A biquad section is the three-tap FIR `(b0, b1, b2)` followed by the second-order IIR `(a1, a2)`, each with its own
memory. The band merge and the encoder's band split use the allpass form FIR `(c2, c1, 1)`, IIR `(c1, c2)`.

## Seventeen-tap FIR

Used by the LPC postfilter (`postfilter.md`) with coefficients `c[0..16]`, tap by tap over the block:

```
if c0 == 1:  y[n] = c1 * x[n-1] + x[n];  first = 2
else:        y[n] = c0 * x[n];           first = 1
for k = first .. 16:  y[n] = c[k] * x[n-k] + y[n]          (for all n, then the next k)
```

Implementation: `internal.decoder.Filters`.
