"""Read the Android ELF metadata used by the QEMU runtime fetcher."""

from __future__ import annotations

import re
import struct
from dataclasses import dataclass


ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")
DYNAMIC_ENTRY = struct.Struct("<qQ")
VERSION_NEED = struct.Struct("<HHIII")
PAGE_SIZE = 16 * 1024


@dataclass(frozen=True)
class Elf:
    interpreter: str | None
    needed: tuple[str, ...]
    soname: str | None
    runpath: str | None
    android_api: int | None
    ndk: str | None
    load_alignments: tuple[int, ...]
    names: tuple[tuple[int, str], ...]


def read_elf(data: bytes) -> Elf:
    header = ELF_HEADER.unpack_from(data)
    ident, object_type, machine, version, _, phoff, _, _, _, phsize, phnum, *_ = header
    if ident[:7] != b"\x7fELF\x02\x01\x01" or machine != 183 or object_type != 3 or version != 1:
        raise ValueError("expected a little-endian AArch64 ET_DYN object")
    if phsize != PROGRAM_HEADER.size or not 0 < phnum < 65535:
        raise ValueError("invalid ELF program header table")

    sections = [PROGRAM_HEADER.unpack_from(data, phoff + i * phsize) for i in range(phnum)]
    loads = [entry for entry in sections if entry[0] == 1]
    for _, _, offset, address, _, filesz, memsz, align in loads:
        if filesz > memsz or offset + filesz > len(data):
            raise ValueError("ELF PT_LOAD extends outside the file")
        if align < PAGE_SIZE or align & (align - 1) or (address - offset) % align:
            raise ValueError(f"PT_LOAD has invalid 16 KiB alignment (p_align={align:#x})")
    if not loads:
        raise ValueError("ELF has no PT_LOAD segment")

    def translate(address: int, size: int) -> int:
        for _, _, offset, start, _, filesz, _, _ in loads:
            if start <= address and address + size <= start + filesz:
                return offset + address - start
        raise ValueError("ELF dynamic metadata is outside the file-backed PT_LOAD segments")

    interpreter = None
    android_api = None
    ndk = None
    entries = []
    for kind, _, offset, _, _, filesz, _, _ in sections:
        end = offset + filesz
        if end > len(data):
            raise ValueError("ELF program header extends outside the file")
        if kind == 2:  # PT_DYNAMIC
            for pos in range(offset, end, DYNAMIC_ENTRY.size):
                tag, value = DYNAMIC_ENTRY.unpack_from(data, pos)
                if tag == 0:
                    break
                entries.append((tag, value))
            else:
                raise ValueError("ELF dynamic table has no DT_NULL terminator")
        if kind == 3:  # PT_INTERP
            interpreter = data[offset:end].removesuffix(b"\0").decode("ascii")
        if kind == 4:  # PT_NOTE
            while offset + 12 <= end:
                namesz, descsz, note_type = struct.unpack_from("<III", data, offset)
                name = data[offset + 12 : offset + 12 + namesz]
                desc = offset + 12 + ((namesz + 3) & ~3)
                offset = desc + ((descsz + 3) & ~3)
                if offset > end:
                    raise ValueError("ELF note extends outside PT_NOTE")
                if name == b"Android\0" and note_type == 1 and descsz >= 4:
                    android_api = struct.unpack_from("<I", data, desc)[0]
                    ndk = data[desc + 4 : desc + min(descsz, 68)].split(b"\0", 1)[0].decode("ascii") or None

    tags = dict(entries)
    if 5 not in tags or 10 not in tags:
        raise ValueError("ELF has no dynamic string table")
    strsize = tags[10]
    strtab = translate(tags[5], strsize)

    def string(offset: int) -> str:
        if not 0 <= offset < strsize:
            raise ValueError("ELF string index is outside DT_STRTAB")
        start = strtab + offset
        end = data.find(b"\0", start, strtab + strsize)
        if end == -1:
            raise ValueError("unterminated ELF dynamic string")
        return data[start:end].decode("ascii")

    needed = tuple(string(value) for tag, value in entries if tag == 1)
    soname = string(tags[14]) if 14 in tags else None
    runpath = string(tags[29]) if 29 in tags else string(tags[15]) if 15 in tags else None
    offsets = {value for tag, value in entries if tag in (1, 14)}

    # The loader also resolves DT_VERNEED entries against these filenames.
    verneed = tags.get(0x6FFFFFFE, 0)
    for _ in range(tags.get(0x6FFFFFFF, 0)):
        pos = translate(verneed, VERSION_NEED.size)
        version, _, filename, _, next_entry = VERSION_NEED.unpack_from(data, pos)
        if version != 1:
            raise ValueError("unknown ELF version need format")
        offsets.add(filename)
        if next_entry == 0:
            break
        verneed += next_entry

    return Elf(interpreter, needed, soname, runpath, android_api, ndk,
               tuple(entry[-1] for entry in loads), tuple((strtab + idx, string(idx)) for idx in sorted(offsets)))


def apk_library_name(name: str) -> str:
    """Give a versioned DT_NEEDED a same-length, Android-extractable basename."""
    match = re.fullmatch(r"(lib[A-Za-z0-9_+.-]+)\.so(\.[0-9][0-9.]*)?", name)
    if not match:
        raise ValueError(f"unsupported ELF dependency name {name!r}")
    prefix, version = match.groups()
    if version is None:
        return name
    return f"{prefix}_{version[1:]}.so"


def rename_libraries(data: bytes, elf: Elf, aliases: dict[str, str]) -> bytes:
    patched = bytearray(data)
    for offset, original in elf.names:
        renamed = aliases.get(original, original)
        if len(renamed) != len(original):
            raise ValueError(f"ELF rewrite must keep the string length for {original}")
        patched[offset : offset + len(original)] = renamed.encode("ascii")
    result = bytes(patched)
    resolved = read_elf(result)
    if resolved.needed != tuple(aliases.get(name, name) for name in elf.needed):
        raise ValueError("ELF rewrite changed an unexpected DT_NEEDED string")
    if resolved.soname != aliases.get(elf.soname, elf.soname):
        raise ValueError("ELF rewrite changed an unexpected DT_SONAME string")
    if tuple(value for _, value in resolved.names) != tuple(aliases.get(name, name) for _, name in elf.names):
        raise ValueError("ELF rewrite changed an unexpected version dependency string")
    return result
