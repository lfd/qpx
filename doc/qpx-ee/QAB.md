# QPX-EE Assembled Binary

The unit image of the machine `qpx-ee` in the QPX Assembled Binary (QAB,
`.qab`) container ([../QAB.md](../QAB.md)). Its definition is `Qab.scala`
(`srcs/qpx-ee/scala/isa/src/main/scala/qpx`). `qpx-ee gen cheaders` emits the C view
`qpx_ee_qab.h` on top of the container's `qpx_qab.h`, `qpx-ee gen python` the view `qpx_ee_qab.py` on top of `qpx_qab.py`; `qpx gen` writes the container's two. The sources an image is
assembled from are described in [ASM.md](ASM.md).

## Generic chunks

CODE contains 32-bit instruction words ([ISA.md](ISA.md)). The FAULT key of
UNITTEST is a fault code of the execution engine ([MMIO.md](MMIO.md)).

| chunk | key | name    | value                                  |
|-------|-----|---------|----------------------------------------|
| META  | 0   | UNIT_ID | the value of the `.meta` key `UNIT_ID` |

The assembler stores UNIT_ID and the disassembler prints it. The host and the
loader select an image by the unit field of its header and do not read
UNIT_ID.

## Machine chunks

| type | name          | contents                                                 |
|------|---------------|----------------------------------------------------------|
| 0x80 | PROFILES      | the per-channel profile memory image                     |
| 0x81 | PROFILE_NOTES | `u32 count`, `{ u32 ch, u32 prof, u32 len, note, pad4 }` |
| 0x82 | WAVEFORMS     | `u32 count`, `{ u32 id, char name[16] }`                 |
| 0x83 | RESULTMAP     | `u32 count`, `{ u32 lbit, u32 len, name, pad4 }`         |
| 0x84 | UNIT_MASK     | `n × u32`: word w contains units 32w to 32w+31           |

`Qab.scala` and the Python reader (`srcs/qpx-python/qpx/qab.py`) reject a
container with a unit image of another machine. `qpxsim` skips such a unit
image.

## PROFILES

One block per channel. The payload of a block is the image of that channel's
profile memory, indexed by profile. A reader interprets every record of a
block by the type of the block. The assembler sets it to the type of the
`.profile` row with the lowest `prof` on that channel.

```
u32 total_size      the channel blocks that follow
per channel:
    u32 ch
    u32 type        0 xy, 1 ro_o, 2 flux
    u32 size        payload bytes; size / record size is the count
    records
```

| type   | record                                                           | bytes |
|--------|------------------------------------------------------------------|-------|
| `xy`   | `u32 wave_id, u16 phase, u16 turn, f64 amplitude, f64 frequency` | 24    |
| `flux` | `u32 wave_id, u16 swap, u16 cphase, f64 amplitude, f64 duration` | 24    |
| `ro_o` | `f64 frequency, f64 gain`                                        | 16    |

The records are dense, and an unused index is a zeroed record. `phase`,
`turn`, `swap` and `cphase` are 16-bit fractions of a turn. The field order of
a record differs from the field order of a `.profile` row, which also states
the angles in degrees ([ASM.md](ASM.md)).

## WAVEFORMS

The chunk binds the `wave_id` of a profile record to its calibration name. The
name is NUL-padded. A reader takes the record size from
`(chunk size - 4) / count`.

## PROFILE_NOTES

One entry per `.profile` row with a note. A reader joins an entry to its
profile by `(ch, prof)`. `qpxsim` checks each note against the layout
([ASM.md](ASM.md)).

## RESULTMAP

One entry per `.result` row. `lbit` is the index N of the local bit `lN`, and
`name` the qubit.

## UNIT_MASK

The chunk is present iff `.meta` declares `UNIT_MASK`, and it contains at
least one word.

## The loader

The loader accepts a unit image and rejects a system image. It verifies that
the machine of the image is `qpx-ee`, that its unit is the unit the loader
runs on, and that CODE is present with a size of whole words. It loads CODE
into the engine. It then clears the unit mask of the engine and writes the
words of the UNIT_MASK chunk into the `UNIT_MASK` registers
([MMIO.md](MMIO.md)). Without the chunk the mask is 0.
