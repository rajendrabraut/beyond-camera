import assert from 'node:assert/strict'
import test from 'node:test'
import { webmHeader, webmPicture } from '../renderer/webm.js'

/** Reads one element at [at]: its id, content and end. */
function read(data, at) {
  const length = first => Math.clz32(first) - 23
  const idSize = length(data[at])
  const id = Buffer.from(data.slice(at, at + idSize)).toString('hex')
  const sizeSize = length(data[at + idSize])
  let size = data[at + idSize] & (255 >> sizeSize)
  for (let i = 1; i < sizeSize; i++) size = size * 256 + data[at + idSize + i]
  const start = at + idSize + sizeSize
  return { id, content: data.slice(start, start + size), start, end: start + size }
}

test('pictures follow each other at 30 per second', () => {
  for (const [index, time] of [[0, 0], [30, 1000], [9000, 300000]]) {
    const cluster = read(webmPicture(index, index === 0, new Uint8Array(300).fill(7)), 0)
    assert.equal(cluster.id, '1f43b675')
    const stamp = read(cluster.content, 0)
    assert.equal(Buffer.from(stamp.content).readUInt32BE(), time)
    const block = read(cluster.content, stamp.end)
    assert.deepEqual([block.id, block.content.length, block.content[3]], ['a3', 304, index === 0 ? 0x80 : 0])
  }
})

test('the header names the format and size', () => {
  const header = webmHeader(1920, 1080)
  const ebml = read(header, 0)
  assert.equal(ebml.id, '1a45dfa3')
  assert.equal(Buffer.from(header.slice(ebml.end, ebml.end + 4)).toString('hex'), '18538067')
  const info = read(header, ebml.end + 12)
  const tracks = read(header, info.end)
  assert.deepEqual([info.id, tracks.id, tracks.end], ['1549a966', '1654ae6b', header.length])
  assert.ok(Buffer.from(tracks.content).includes(Buffer.from([0x07, 0x80])) && Buffer.from(tracks.content).includes(Buffer.from([0x04, 0x38])))
})
