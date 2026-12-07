// SPDX-License-Identifier: GPL-2.0-only
// The wire primitives of the .qab container: little-endian, and every
// variable-length field padded to the next 4-byte boundary.

package qpx.qab

import scala.collection.mutable

class Buf {
  val bytes = mutable.ArrayBuffer[Byte]()

  def size : Int = bytes.size
  def toArray : Array[Byte] = bytes.toArray
  def toSeq : Seq[Byte] = bytes.toVector

  def u16(v : Long) : Buf = {
    for (i <- 0 until 2) bytes += ((v >> (8 * i)) & 0xff).toByte
    this
  }

  def u32(v : Long) : Buf = {
    for (i <- 0 until 4) bytes += ((v >> (8 * i)) & 0xff).toByte
    this
  }

  def u64(v : Long) : Buf = {
    for (i <- 0 until 8) bytes += ((v >> (8 * i)) & 0xff).toByte
    this
  }

  def f64(v : Double) : Buf = u64(java.lang.Double.doubleToLongBits(v))
  def zeros(n : Int) : Buf = { for (_ <- 0 until n) bytes += 0; this }
  def pad : Buf = { while (bytes.size % 4 != 0) bytes += 0; this }
  def raw(b : Buf) : Buf = { bytes ++= b.bytes; this }
  def raw(s : Seq[Byte]) : Buf = { bytes ++= s; this }

  def str(s : String) : Buf = {
    val utf8 = s.getBytes("UTF-8")
    u32(utf8.length)
    bytes ++= utf8
    pad
  }

  /** A fixed field, NUL-padded; the terminator always fits. */
  def strN(s : String, n : Int) : Buf = {
    val utf8 = s.getBytes("UTF-8")
    require(utf8.length < n, s"'$s' does not fit $n bytes NUL-terminated")
    bytes ++= utf8
    zeros(n - utf8.length)
  }

  /** A chunk: its type, its payload size, the payload, padded. */
  def chunk(typ : Int, payload : Buf) : Buf =
    u32(typ).u32(payload.size).raw(payload).pad

  def chunk(typ : Int, payload : Seq[Byte]) : Buf =
    u32(typ).u32(payload.size).raw(payload).pad

  /** A counted block: how many entries follow, then the entries. */
  def count[T](items : Seq[T])(entry : T => Unit) : Buf = {
    u32(items.size)
    items.foreach(entry)
    this
  }
}

class Rd(bytes : Array[Byte], var at : Int = 0) {
  private def need(n : Int) : Unit =
    require(at >= 0 && n >= 0 && n <= bytes.length - at,
      s"qab: truncated at offset $at (stale artifact? rebuild)")

  def u16() : Long = {
    need(2)
    val v = (0 until 2).map(i => (bytes(at + i).toLong & 0xff) << (8 * i)).reduce(_ | _)
    at += 2
    v
  }

  def u32() : Long = {
    need(4)
    val v = (0 until 4).map(i => (bytes(at + i).toLong & 0xff) << (8 * i)).reduce(_ | _)
    at += 4
    v
  }

  def u64() : Long = {
    need(8)
    val v = (0 until 8).map(i => (bytes(at + i).toLong & 0xff) << (8 * i)).reduce(_ | _)
    at += 8
    v
  }

  def int() : Int = u32().toInt
  def f64() : Double = java.lang.Double.longBitsToDouble(u64())
  def skip(n : Int) : Unit = at += n
  def pad() : Unit = at += (4 - at % 4) % 4

  def str() : String = {
    val len = int()
    need(len)
    val s = new String(bytes, at, len, "UTF-8")
    at += len
    pad()
    s
  }

  def strN(n : Int) : String = {
    need(n)
    val s = new String(bytes, at, n, "UTF-8")
    at += n
    s.takeWhile(_ != 0)
  }

  def count[T](entry : => T) : Seq[T] = {
    val n = int()
    require(n >= 0, s"qab: negative count at offset ${at - 4}")
    (0 until n).map(_ => entry)
  }
}
