package chipyard.example.cxl

import chisel3._
import chisel3.util._

/** A toy CXL.mem device: memory with a fixed latency.
  *
  * - accepts one request per cycle; a write (RwD) has priority over a read (Req)
  * - a write goes into the memory right away; a read takes its data right away
  * - every accepted request waits in an in-order queue until `latency` cycles have passed,
  *   then it is answered: Cmp (NDR) for a write, MemData (DRS) for a read
  * - up to `depth` requests can be outstanding, each with its own tag
  *
  * @param link    link parameters (widths)
  * @param lines   size of the memory in 64 B lines (power of two; higher address bits are ignored)
  * @param latency cycles from accepting a request until its answer may leave
  * @param depth   max outstanding requests
  */
class CXLMemDevice(link: CXLLinkParams, lines: Int, latency: Int = 20, depth: Int = 8) extends Module {
  require(isPow2(lines), "lines must be a power of two")
  require(latency >= 1)

  val io = IO(Flipped(new CXLMemPort(link)))

  val mem = Mem(lines, UInt(link.dataBits.W))

  // Free-running cycle counter; 64 bits, so it never wraps in a simulation
  val now = RegInit(0.U(64.W))
  now := now + 1.U

  class Pending extends Bundle {
    val write = Bool()
    val tag   = UInt(link.tagBits.W)
    val data  = UInt(link.dataBits.W) // read data (unused for writes)
    val due   = UInt(64.W)
  }
  val pending = Module(new Queue(new Pending, depth))

  // ---- accept: writes first, then reads, one per cycle, only while the queue has room
  val takeWrite = io.rwd.valid
  io.rwd.ready := pending.io.enq.ready
  io.req.ready := pending.io.enq.ready && !io.rwd.valid

  val lineIdx = Mux(takeWrite, io.rwd.bits.addr, io.req.bits.addr)(log2Ceil(lines) - 1, 0)
  when (io.rwd.fire) { mem.write(lineIdx, io.rwd.bits.data) }

  pending.io.enq.valid      := io.rwd.valid || io.req.valid
  pending.io.enq.bits.write := takeWrite
  pending.io.enq.bits.tag   := Mux(takeWrite, io.rwd.bits.tag, io.req.bits.tag)
  pending.io.enq.bits.data  := mem.read(lineIdx) // combinational read, sees all earlier writes
  pending.io.enq.bits.due   := now + latency.U

  // ---- answer: the oldest request, once it is due
  val head = pending.io.deq.bits
  val due  = pending.io.deq.valid && now >= head.due

  io.ndr.valid     := due && head.write
  io.ndr.bits.tag  := head.tag
  io.drs.valid     := due && !head.write
  io.drs.bits.tag  := head.tag
  io.drs.bits.data := head.data
  pending.io.deq.ready := due && Mux(head.write, io.ndr.ready, io.drs.ready)
}
