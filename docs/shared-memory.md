# Reading the v1 section arena

The bridge owns the file. Map the advertised path read-only for the current session only. Validate the descriptor, file size, all offsets, strides and slot bounds before use. All fields are little-endian, offsets absolute. The first 4096 bytes contain:

| Offset | Data |
| --- | --- |
| 0 | ASCII `LITMUSS1` |
| 8, 12, 16, 20 | u32 version 1, slot count, logical slot stride 16384, metadata stride 64 |
| 24, 32 | u64 metadata and mask bases |
| 40, 48 | u64 write sequence and palette hash |
| 56, 64, 72, 80 | u64 mask, state ID, sky and block light plane bases |

`ShmSectionBatch` maps (dimension index in AuthResponse, chunk X, section Y, chunk Z) to a slot and generation. Flags: 1 empty (no slot; do not dereference), 2 light present, 4 unmapped (evict). Unknown terrain is not air. Share mappings across bots. Unmap on session teardown.

Metadata at `meta_base + 64 * slot`: u64 generation at 0, four signed i32 coordinates in the order above at 8, flags u32 at 24, nonempty count u16 at 28. Use acquire reads of generation before and after access. Reject odd, changed or nonmatching generations, mismatched coordinates and retired slots. Do not retain a slice after validation. This protects slot replacement, not an atomic world snapshot: in-place block updates write state then mask without changing generation.

For voxel `i = (y & 15) << 8 | (z & 15) << 4 | (x & 15)`, add `slot * plane_stride` to each plane base. Mask stride 4096, byte `i` (bits 0–4: solid, liquid, climbable, hazardous, interactable); state stride 8192, u16 at `2*i`; each light stride 2048, byte `i/2` with even index in low nibble. The entry data offset and size describe the mask plane alone, **not** 16 KiB of contiguous voxel data. Use the negotiated palette to interpret state IDs.
