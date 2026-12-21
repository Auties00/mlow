# Tournament searches

The encoder finds maxima with a tournament tree: the index of the largest value (argmax), and the indices of the `k`
largest values in decreasing order (top-k). The pitch search, the LSF quantizer and the pulse search use them. Their
tie rules decide which index wins among equal values, so an implementation must reproduce the tree exactly. Up to 187
values are searched.

## The tree

For `n` values `x[0..n)`, with `h = (n + 1) / 2`:

1. The bottom level pairs `x[i]` with `x[i + h]` for `i < n - h`, keeping `a > b ? a : b`, and copies `x[n - h]` after
   them (the unpaired middle value when `n` is odd).
2. Further levels halve the level below: element `i` of the new level is the larger of elements `i` and
   `i + size / 2` of the level below (`size` its length), again as `a > b ? a : b`. Levels are built only while the
   length of the level being halved is even: none when `(n + 1) & 2` is set, else repeatedly until the level just
   halved had bit 1 set.
3. The top level is scanned linearly for its first strict maximum (`best < v` replaces).
4. The winner descends level by level: from position `i` in a level of length `size`, it moves to `i + size` in the
   level below when `tree[i] < tree[i + size]`, else stays at `i`.
5. At the leaves, position `i` stands for the pair `x[i]`, `x[i + h]`: the right element wins when it exists
   (`i + h < n`) and `x[i] < x[i + h]`.

So among equal values the left (smaller-index) one wins at every level.

## Argmax

One descent of the tree.

## Top-k

`k` descents, rebuilding the path after each:

- Each bottom pair keeps a count of its wins (eight bits). The first time a pair wins, the larger element is taken
  (the right one when `x[right] > x[left]`, else the left), and the pair's tree node is replaced by the other element.
  The second time, the element not taken the first time is taken (the right one when `x[right] <= x[left]`, the left
  one when `x[right] > x[left]`), and the node is replaced by `-FLT_MAX`. A leaf without a partner (`i + h >= n`) is
  taken and replaced by `-FLT_MAX`.
- After each replacement the path from that node to the top is recomputed with `a > b ? a : b`, unless the `k`-th
  index has just been taken.

Implementation: `internal.encoder.Tournament`.
