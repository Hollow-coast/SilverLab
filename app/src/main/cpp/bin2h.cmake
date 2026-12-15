# Converts a SPIR-V binary file into a C++ header containing a uint32_t array.
file(READ "${IN_FILE}" HEX_DATA HEX)
string(LENGTH "${HEX_DATA}" HEX_LEN)
math(EXPR WORD_COUNT "${HEX_LEN} / 8")

set(OUT_STR "// Auto-generated from ${IN_FILE} — do not edit\n#pragma once\n#include <cstdint>\n#include <cstddef>\n\n")
string(APPEND OUT_STR "static const uint32_t ${VAR_NAME}[] = {\n")

# Convert little-endian 4-byte chunks (8 hex chars) to 0xDDCCBBAA
string(REGEX REPLACE "([0-9a-f][0-9a-f])([0-9a-f][0-9a-f])([0-9a-f][0-9a-f])([0-9a-f][0-9a-f])" "0x\\4\\3\\2\\1u, " WORDS "${HEX_DATA}")
string(APPEND OUT_STR "${WORDS}\n};\n")
string(APPEND OUT_STR "static const size_t ${VAR_NAME}_SIZE = sizeof(${VAR_NAME});\n")

file(WRITE "${OUT_FILE}" "${OUT_STR}")
