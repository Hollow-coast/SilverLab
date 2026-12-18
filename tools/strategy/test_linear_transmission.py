import struct
import unittest
import zlib

from linear_transmission import all_codes_archive, validate
from negative_wire import encode


def chunk(tag, data):
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(data, zlib.crc32(tag)))


def png(compressed, anc=b"", bits=16, gamma=100000):
    signature = b"\x89PNG\r\n\x1a\n"
    return (signature + chunk(b"IHDR",struct.pack(">IIBBBBB",2,2,bits,0,0,0,0)) +
            chunk(b"gAMA",struct.pack(">I",gamma)) + anc +
            chunk(b"IDAT",compressed) + chunk(b"IEND",b""))


class LinearTransmissionTest(unittest.TestCase):
    def setUp(self):
        self.archive = encode(2,2,750,0,[0,4,4,0])
        self.raw = b"\0\xff\xff\x00\x07\0\x00\x07\xff\xff"
        self.good = zlib.compress(self.raw)

    def reject(self, payload):
        with self.assertRaises((ValueError,zlib.error)):
            validate(self.archive,payload)

    def test_pure_16bit_gamma_and_orientation(self):
        found = validate(self.archive,png(self.good))
        self.assertEqual((found["width"],found["height"],found["min_code"],found["max_code"],
                          found["not_promoted_8bit"]),(2,2,7,65535,2))
        self.reject(png(zlib.compress(self.raw[::-1])))
        self.reject(png(zlib.compress(b"\0"+self.raw)))

    def test_invalid_profile_gamma_alpha_or_depth(self):
        self.reject(png(self.good,anc=chunk(b"sRGB",b"\0")))
        self.reject(png(self.good,gamma=45455))
        self.reject(png(self.good,bits=8))
        crc = bytearray(png(self.good))
        crc[-1] ^= 1
        self.reject(crc)

    def test_bad_stream_truncation_and_out_of_band(self):
        self.reject(png(self.good[2:-4]))  # raw DEFLATE is not PNG's zlib stream
        self.reject(png(self.good+self.good))
        self.reject(png(self.good[:-1]))
        self.reject(png(zlib.compress(self.raw*30)))
        self.reject(png(self.good)+b"junk")
        self.assertEqual(len(all_codes_archive()),64+2*65536)


if __name__=="__main__":
    unittest.main()
