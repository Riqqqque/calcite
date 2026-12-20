"""Inspect the named exports of our own 64-bit release libraries without loading them."""
import struct


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def string(data, index):
    end = data.find(b"\0", index)
    require(0 <= index <= end, "Bad native name table")
    return data[index:end]


def windows_exports(data, arm):
    pe, = struct.unpack_from("<I", data, 60)
    require(data[:2] == b"MZ" and data[pe:pe + 4] == b"PE\0\0", "Expected a Windows DLL")
    machine, count, header, flags = struct.unpack_from("<HH12xHH", data, pe + 4)
    require(machine == (0xaa64 if arm else 0x8664) and flags & 0x2000, "Wrong DLL architecture or type")
    optional = pe + 24
    require(data[optional:optional + 2] == b"\x0b\x02" and header >= 120, "Expected PE32+")
    sections = [struct.unpack_from("<III", data, optional + header + 40 * i + 12)
                for i in range(count)]

    def offset(rva):
        for address, size, pos in sections:
            if address <= rva < address + size:
                return pos + rva - address
        raise ValueError("Missing PE section for an export")

    rva, size = struct.unpack_from("<II", data, optional + 112)
    require(rva and size >= 40, "Missing PE export table")
    entries, n, funcs, names, ordinals = struct.unpack_from("<IIIII", data, offset(rva) + 20)
    require(0 < n <= len(data) // 4, "Invalid PE export count")
    funcs, names, ordinals = map(offset, (funcs, names, ordinals))
    symbols = set()
    for i in range(n):
        name, = struct.unpack_from("<I", data, names + i * 4)
        ordinal, = struct.unpack_from("<H", data, ordinals + i * 2)
        require(ordinal < entries, "Bad PE ordinal")
        entry, = struct.unpack_from("<I", data, funcs + ordinal * 4)
        if entry and not rva <= entry < rva + size:
            symbols.add(string(data, offset(name)))
    return symbols


def linux_exports(data, arm):
    require(data[:6] == b"\x7fELF\x02\x01" and
            struct.unpack_from("<HH", data, 16) == (3, 183 if arm else 62),
            "Expected a native little-endian ELF64 shared library")
    start, = struct.unpack_from("<Q", data, 40)
    step, n = struct.unpack_from("<HH", data, 58)
    require(step == 64 and 0 < n <= len(data) // step, "Bad ELF64 section table")

    def section(index):
        require(index < n, "Missing ELF64 section")
        base = start + index * step
        kind, file, size, link = struct.unpack_from("<I16xQQI", data, base + 4)
        require(file + size <= len(data), "Truncated ELF64 data")
        return kind, data[file:file + size], link

    for index in range(n):
        if struct.unpack_from("<I", data, start + index * step + 4)[0] != 11:  # SHT_DYNSYM
            continue
        _, table, link = section(index)
        kind, names, _ = section(link)
        require(kind == 3 and len(table) % 24 == 0, "Malformed ELF64 symbols")
        return {string(names, name) for name, info, visibility, defined in struct.iter_unpack("<IBBH16x", table)
                if defined and info >> 4 in (1, 2) and info & 15 == 2 and visibility & 3 in (0, 3)}
    raise ValueError("Missing ELF64 dynamic symbols")


def validate(data, plugin, windows, arm):
    try:
        exports = (windows_exports if windows else linux_exports)(data, arm)
    except struct.error as e:
        raise ValueError("Truncated native library") from e
    required = {"calx_init", "calx_plugin_info", "calcite_v1_plugin_abi", "calcite_v1_bind",
                "calcite_v1_on_load", "calcite_v1_on_call", "calcite_v1_on_unload"}
    if plugin == "bedrock_identity":
        required.update("Java_org_calcite_bedrock_Identity_" + fn for fn in ("ready", "reserve", "release", "formsEnabled", "hasFormSession", "formCurrent", "dispatchForms", "formResult"))
        linux_keys = {b"Java_org_calcite_bedrock_Identity_" + name for name in (
            b"createStartupKey", b"validStartupKey", b"closeStartupKey",
        )}
        require(linux_keys.isdisjoint(exports) if windows else linux_keys <= exports,
                "Unexpected anonymous identity file exports")
        require(b"local:identity" in data and b"live:bedrock_ui" in data, "Missing local identity provider or live menu target")
    elif plugin == "bedrock_menu":
        require(b"bedrock_menu" in data and b"bedrock_ui" in data, "Menu lacks its plugin or service ID")
    elif plugin == "bedrock":
        require(b"JNI_CreateJavaVM\0" in data and b"(I)V\0" in data, "Missing port-aware Java VM bootstrap")
        require(b"stopRequested\0" in data and b"()Z\0" in data, "Missing native startup cancellation check")
        option = b"-XX:+PerfDisableSharedMem"
        require((option not in data if windows else option + b"\0" in data)
                and b"-XX:-PerfDisableSharedMem" not in data, "Unexpected HotSpot perfdata option")
    else:
        raise ValueError("Unknown plugin")
    missing = sorted(name for name in required if name.encode() not in exports)
    require(not missing, f"{plugin} is missing exports: {', '.join(missing)}")
    markers = (b"[Bedrock] Provider ", b"at %d code %d", b"JVM returned %d", b"Invoke bootstrap",
               b"status.txt", "status.txt".encode("utf-16-le"), b"lifecycle.txt")
    require(not any(marker in data for marker in markers), "Diagnostic or fixture library rejected")
    if windows:
        at = data.find(b"RSDS")
        if at >= 0:
            ref = string(data, at + 24)
            require(b"/" not in ref and b"\\" not in ref and b":" not in ref,
                    "Unexpected absolute or nested debug file reference")
