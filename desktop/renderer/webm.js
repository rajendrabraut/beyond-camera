// The smallest WebM file that plays: one VP8 picture track. Needed for time-lapse, where pictures taken seconds apart
// play at 30 per second; the browser's own recorder only writes real time.

const bytes = (...parts) => Uint8Array.from(parts.flatMap(p => (typeof p === 'string' ? [...p].map(c => c.charCodeAt(0)) : [...p])))
const number = (value, size) => Array.from({ length: size }, (_, i) => Math.floor(value / 256 ** (size - 1 - i)) & 255)
const element = (id, ...content) => {
  const body = bytes(...content)
  return bytes(id, [0x10 | (body.length >>> 24), ...number(body.length & 0xffffff, 3)], body)
}
const UNKNOWN = [0x01, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff] // length not known yet: the file is written as it grows

export const FPS = 30

export function webmHeader(width, height) {
  return bytes(
    element([0x1a, 0x45, 0xdf, 0xa3],
      element([0x42, 0x86], [1]), element([0x42, 0xf7], [1]), element([0x42, 0xf2], [4]), element([0x42, 0xf3], [8]),
      element([0x42, 0x82], 'webm'), element([0x42, 0x87], [2]), element([0x42, 0x85], [2])),
    [0x18, 0x53, 0x80, 0x67], UNKNOWN,
    element([0x15, 0x49, 0xa9, 0x66], element([0x2a, 0xd7, 0xb1], number(1_000_000, 3)), // times are in milliseconds
      element([0x4d, 0x80], 'Beyond Camera'), element([0x57, 0x41], 'Beyond Camera')),
    element([0x16, 0x54, 0xae, 0x6b], element([0xae],
      element([0xd7], [1]), element([0x73, 0xc5], [1]), element([0x83], [1]), element([0x86], 'V_VP8'),
      element([0x23, 0xe3, 0x83], number(Math.round(1e9 / FPS), 4)),
      element([0xe0], element([0xb0], number(width, 2)), element([0xba], number(height, 2)))))
  )
}

/** Picture number [index]; each one gets a cluster of its own. */
export function webmPicture(index, key, data) {
  const time = Math.round((index * 1000) / FPS)
  return element([0x1f, 0x43, 0xb6, 0x75], element([0xe7], number(time, 4)), element([0xa3], [0x81, 0, 0, key ? 0x80 : 0], data))
}
