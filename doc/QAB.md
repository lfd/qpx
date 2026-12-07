# QPX Assembled Binary

The QPX Assembled Binary (QAB, `.qab`) is the container that transports a
program from the assembler to the loader. It is ELF-like: a sequence of typed
sections, called chunks in the code, with the code, the symbols and the tables
of a program. Its definition is `Container.scala` (`srcs/qpx-platform/scala/qab`),
and the C reader is `qab.c` (`srcs/qpx-platform/c`).

| term    | meaning                                                             |
|---------|---------------------------------------------------------------------|
| system  | the installation: a set of control units                            |
| unit    | a control unit; it executes one program                             |
| node    | a participant of the system with a segment: a unit or a decoder     |
| segment | the 32 global bits of one node; a unit id is a segment number       |
| decoder | a node that executes a decoder model instead of instructions        |
| machine | the type of execution engine a unit image is built for              |
| loader  | the software on the control processor of a unit that loads an image |

The machine defines the chunks beyond the generic ones:

| machine  | definition                     |
|----------|--------------------------------|
| `qpx-ee` | [qpx-ee/QAB.md](qpx-ee/QAB.md) |

## Container

All fields are little-endian. In the layouts below, `pad4` denotes zero bytes
up to the next 4-byte boundary.

An image is a header followed by chunks up to its end. There are two images:

| image  | magic      | contents            |
|--------|------------|---------------------|
| system | 0x31424151 | the units' programs |
| unit   | 0x32424151 | one unit's program  |

```
system image
    u32 magic       "QAB1"
    chunks
```

```
unit image
    u32 magic       "QAB2"
    char machine[8] NUL-terminated
    u32 unit        the unit id
    chunks
```

```
chunk
    u32 type
    u32 size        payload bytes, without this header
    payload
    pad4
```

A `.qab` file contains either image. The payload of a UNIT chunk is a unit
image, byte for byte what is loaded onto a unit. The host and the loader
select the program of a unit by the unit field of the unit image header. The
format does not constrain the machine fields of the units of a system image.

A unit image always contains CODE. Every other chunk is omitted when it is
empty. A reader skips a type it does not know by its size. For a chunk whose
size exceeds its image, `Container.scala` rejects the image, and `qab.c` and
the Python reader (`srcs/qpx-python/qpx/qab.py`) end the chunk sequence in
front of it.

A system image with one unit, whose program is one instruction word, is 40
bytes long:

```
00  51 41 42 31                 magic "QAB1"
04  00 00 00 00                 type UNIT
08  1c 00 00 00                 size 28
0c      51 41 42 32             magic "QAB2"
10      71 70 78 2d 65 65 00 00 machine "qpx-ee"
18      01 00 00 00             unit 1
1c      00 00 00 00             type CODE
20      04 00 00 00             size 4
24      78 56 34 12             the instruction word 0x12345678
```

The 28 bytes from offset 0x0c on are the unit image.

## Chunks

Each image has its own type numbers, an append-only registry.

### System chunks

| type | name     | contents                                                         |
|------|----------|------------------------------------------------------------------|
| 0    | UNIT     | a unit image                                                     |
| 1    | UNITTEST | `u32 count`, `{ u32 key, u32 value }`                            |
| 2    | DECODER  | `u32 segment`, `u32 len, model, pad4`, `u32 len, map, pad4`      |

The assembler writes one UNIT chunk per unit and one DECODER chunk per
declared decoder. It writes the UNITTEST chunk into the unit image.

### Unit chunks

| type        | name     | contents                                       |
|-------------|----------|------------------------------------------------|
| 0           | CODE     | the instruction words in program order         |
| 1           | SYMTAB   | `u32 count`, `{ u32 pc, u32 len, name, pad4 }` |
| 2           | UNITTEST | `u32 count`, `{ u32 key, u32 value }`          |
| 3           | META     | `u32 count`, `{ u32 key, u32 value }`          |
| 0x80 and up | none     | defined by the machine                         |

The machine defines the instruction word of CODE and the keys of META.
UNITTEST and META contain the declared keys alone. A reader ignores a key it
does not know.

### UNITTEST keys

| key | name    | value                    |
|-----|---------|--------------------------|
| 0   | STOP_PC | the expected stop pc     |
| 1   | PULSES  | the expected pulse count |
| 2   | CYCLES  | the expected run cycles  |
| 3   | FAULT   | the expected fault code  |

## Source text

`qpx asm disasm` prints a container of any machine as source text in the
block structure every machine's assembler shares
(`srcs/qpx-platform/scala/asm`), and `qpx asm assemble` writes the container
back:

```
.unittest
CYCLES  = 1000

.decoder 2 lookup
map text
.end

.unit 0 qpx-ee
loop:
    0x12345678
    0x9abcdef0

.unittest
STOP_PC = loop
PULSES  = 1

.meta
0x0     = 3

.chunk 0x80
    0000  00 01 02 03 04 05 06 07  08 09 0a 0b 0c 0d 0e 0f
.end
```

`.unit N machine` and `.decoder N model` each open a block that `.end`
closes. The system's UNITTEST is a `.unittest` section outside them, with
numeric values. CODE is one 32-bit word per line, SYMTAB the labels in front of the
words, UNITTEST the `.unittest` section with the names of the keys above and
any other key as a number, and
META the `.meta` section with numeric keys. A machine chunk is a `.chunk` of
its type with a hexdump of its payload. A machine's own assembler, such as
`qpx-ee asm` ([qpx-ee/ASM.md](qpx-ee/ASM.md)), prints its code and its chunks
in its own form within the same structure.
