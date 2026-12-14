"""Check the runtime frame resolver and required launcher imports against APKs or ELFs.

Requires pyelftools and a host C++17 compiler. Pass --cxx to select g++ or clang++.
"""

import argparse
import io
import lzma
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile

from elftools.elf.elffile import ELFFile


SOURCE = Path(__file__).resolve().parents[1] / "app" / "src"
SLOTS = (
    "SurfaceControl_is_valid",
    "RustMatrix_get",
    "SurfaceControlTransaction_set_matrix",
    "SurfaceControlTransaction_set_position",
    "SurfaceControlTransaction_set_window_crop",
    "SurfaceControlTransaction_set_alpha",
    "SurfaceControlTransaction_set_mi_corner_radii",
)
OTHER_IMPORTS = (
    "SurfaceControl_get_layer_id",
    "SurfaceControl_width",
    "SurfaceControl_height",
    "RustMatrix_set_scale",
    "RustMatrix_post_rotate",
    "RustMatrix_post_translate",
    "AIBinder_transact",
    "RemoteAnimationTarget_is_element",
    "RemoteAnimationTarget_mode",
    "RemoteAnimationTarget_task_id",
    "RemoteAnimationTarget_window_configuration",
    "WindowConfiguration_get_activity_type",
    "RemoteAnimationTarget_leash",
)


def expected_entry(elf):
    # The compressed symbol table is an independent reference. It is not
    # available in the PT_LOAD mappings used by the runtime resolver.
    debugdata = elf.get_section_by_name(".gnu_debugdata")
    if debugdata:
        elf = ELFFile(io.BytesIO(lzma.decompress(debugdata.data())))
    symbols = elf.get_section_by_name(".symtab")
    if not symbols:
        raise ValueError("Missing .symtab and mini debug symbols")
    names = elf.get_section(symbols["sh_link"]).data()
    suffix = b"25SurfaceTransactionApplier12apply_params\0"
    matches = []
    for entry in struct.iter_unpack("<IBBHQQ", symbols.data()):
        name, _, _, _, address, _ = entry
        if names.find(suffix, name, name + 256) < 0:
            continue
        if names[name:names.index(b"\0", name)].endswith(suffix[:-1]):
            matches.append(address)
    if len(matches) != 1:
        raise ValueError(f"Expected one apply_params symbol, found {len(matches)}")
    return matches[0]


def fixture(path):
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as apk:
            image = apk.read("lib/arm64-v8a/libapp_launcher.so")
    else:
        image = path.read_bytes()
    elf = ELFFile(io.BytesIO(image))
    if (elf["e_machine"] != "EM_AARCH64" or not elf.little_endian or elf.elfclass != 64
            or elf["e_type"] != "ET_DYN"):
        raise ValueError("Expected a little-endian AArch64 shared library")
    code, = [segment for segment in elf.iter_segments()
             if segment["p_type"] == "PT_LOAD" and segment["p_flags"] & 1]
    if (code["p_flags"] != 5 or code["p_filesz"] > code["p_memsz"]
            or code["p_vaddr"] + code["p_memsz"] > 0x4000000):
        raise ValueError("Expected one bounded, readable code segment")
    symbols = elf.get_section_by_name(".dynsym")
    entry, = symbols.get_symbol_by_name("app_entry_point") or []
    if (entry["st_info"]["type"] != "STT_FUNC" or entry["st_shndx"] == "SHN_UNDEF"
            or not 0 <= entry["st_value"] - code["p_vaddr"] < code["p_filesz"]):
        raise ValueError("Missing executable launcher entry")
    slots = {}
    for reloc in elf.get_section_by_name(".rela.plt").iter_relocations():
        if reloc["r_info_type"] != 1026:  # R_AARCH64_JUMP_SLOT
            continue
        name = symbols.get_symbol(reloc["r_info_sym"]).name
        if name in SLOTS or name in OTHER_IMPORTS:
            if name in slots:
                raise ValueError(f"Ambiguous PLT import {name}")
            slots[name] = reloc["r_offset"]
    missing = set(SLOTS + OTHER_IMPORTS).difference(slots)
    if missing:
        raise ValueError(f"Missing PLT imports: {sorted(missing)}")
    if len(set(slots.values())) != len(slots):
        raise ValueError("Multiple launcher imports share a PLT slot")
    print(f"app_entry_point=0x{entry['st_value']:x}, {len(slots)} unique frame/gate imports", flush=True)
    expected = expected_entry(elf)
    header = struct.pack("<10Q", code["p_vaddr"], code["p_filesz"], expected,
                         *(slots[name] for name in SLOTS))
    return header + code.data()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("images", type=Path, nargs="+")
    parser.add_argument("--cxx", default=os.environ.get("CXX", "g++"))
    args = parser.parse_args()
    compiler = shutil.which(args.cxx)
    if not compiler:
        parser.error(f"Compiler unavailable: {args.cxx}")
    env = os.environ.copy()
    env["PATH"] = str(Path(compiler).parent) + os.pathsep + env.get("PATH", "")
    with tempfile.TemporaryDirectory() as temp:
        exe = Path(temp) / ("frame_test.exe" if os.name == "nt" else "frame_test")
        subprocess.run([compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
                        "-I", SOURCE / "main/cpp", SOURCE / "test/cpp/frame_resolver_test.cpp",
                        "-o", exe], check=True, env=env)
        for image in args.images:
            print(image, flush=True)
            subprocess.run([exe], input=fixture(image), check=True, env=env)


if __name__ == "__main__":
    main()
