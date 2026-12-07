// SPDX-License-Identifier: GPL-2.0-only
// The C-header emitter of the generated headers: include guard, aligned
// define groups, enums and verbatim blocks.

package qpx.gen

class CHeader(guard : String, banner : String) {
  private val sb = new StringBuilder
  sb ++= s"/* $banner */\n"
  sb ++= s"#ifndef $guard\n#define $guard\n"

  // One aligned group of #defines, preceded by a blank line.
  def defines(entries : Seq[(String, String)]) : this.type = {
    if (entries.isEmpty) return this
    val w = entries.map(_._1.length).max
    sb ++= "\n"
    for ((n, v) <- entries) sb ++= s"#define ${n.padTo(w, ' ')} $v\n"
    this
  }

  def enum(name : String, entries : Seq[(String, Int)]) : this.type = {
    if (entries.isEmpty) return this
    val w = entries.map(_._1.length).max
    sb ++= s"\nenum $name {\n"
    for ((n, v) <- entries) sb ++= s"\t${n.padTo(w, ' ')} = $v,\n"
    sb ++= "};\n"
    this
  }

  // A block taken verbatim after stripMargin, preceded by a blank line.
  def raw(text : String) : this.type = {
    sb ++= "\n" + text.stripMargin.trim + "\n"
    this
  }

  def result : String = sb.toString + s"\n#endif /* $guard */\n"
}
