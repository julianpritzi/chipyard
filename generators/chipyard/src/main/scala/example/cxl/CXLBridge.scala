package chipyard.example.cxl

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.{AddressSet, RegionType, TransferSizes}
import freechips.rocketchip.resources.MemoryDevice
import freechips.rocketchip.tilelink._

/** TileLink -> CXL-lite bridge, one request at a time.
  *
  * TileLink side: a manager for the whole window that takes only whole-line Get and PutFull
  * (that is all the cork passes on; atomics and partial writes are done in the home).
  * CXL side: one CXLMemPort. For now the device model lives inside this module, on a wire;
  * moving it off-chip later means turning that wire into an IO.
  *
  *   Get        (1 beat on A)  -> MemRd            -> MemData -> AccessAckData (8 beats on D)
  *   PutFull    (8 beats on A) -> MemWr (512 bit)  -> Cmp     -> AccessAck     (1 beat on D)
  */
class CXLBridge(address: AddressSet, blockBytes: Int, beatBytes: Int,
                link: CXLLinkParams = CXLLinkParams(), deviceLatency: Int = 20)(implicit p: Parameters)
    extends LazyModule {
  require(link.dataBits == blockBytes * 8, "a CXL message carries exactly one line")

  val device = new MemoryDevice // shows up as "memory@..." in the address map, like the TLRAM did

  val node = TLManagerNode(Seq(TLSlavePortParameters.v1(
    Seq(TLSlaveParameters.v1(
      address         = Seq(address),
      resources       = device.reg("mem"),
      regionType      = RegionType.UNCACHED, // "may be cached": lets the cork offer Acquire to the home
      executable      = true,
      supportsGet     = TransferSizes(blockBytes, blockBytes), // MemRd: whole lines only
      supportsPutFull = TransferSizes(blockBytes, blockBytes), // MemWr: whole lines only
      fifoId          = Some(0))),
    beatBytes  = beatBytes,
    minLatency = 1)))

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val (in, edge) = node.in.head
    val beats = blockBytes / beatBytes

    // ---- the CXL side: a wire for now, the device model hangs off it
    val cxl = Wire(new CXLMemPort(link))
    val dev = Module(new CXLMemDevice(link, lines = (address.mask.toInt + 1) / blockBytes, latency = deviceLatency))
    dev.io <> cxl

    // ---- state of the one request in flight
    val sIdle :: sReq :: sRwd :: sWaitDrs :: sWaitNdr :: sRespData :: sRespAck :: Nil = Enum(7)
    val state = RegInit(sIdle)

    val source = Reg(UInt(edge.bundle.sourceBits.W)) // who asked: the D answer must go back to it
    val size   = Reg(UInt(edge.bundle.sizeBits.W))
    val line   = Reg(UInt(link.addrBits.W))          // device line address (DPA >> 6)
    val buffer = Reg(Vec(beats, UInt((beatBytes * 8).W))) // one line, as beats

    // ---- A: take a Get (1 beat) or collect a PutFull (8 beats)
    val (aFirst, aLast, _, aBeat) = edge.count(in.a)
    in.a.ready := state === sIdle

    when (in.a.fire) {
      when (aFirst) {
        source := in.a.bits.source
        size   := in.a.bits.size
        line   := (in.a.bits.address - address.base.U) >> log2Ceil(blockBytes) // the "HDM decoder"
      }
      when (in.a.bits.opcode === TLMessages.PutFullData) { buffer(aBeat) := in.a.bits.data }
      when (aLast) { state := Mux(in.a.bits.opcode === TLMessages.Get, sReq, sRwd) }
    }

    // ---- CXL requests (tag 0: only one request is ever in flight)
    cxl.req.valid     := state === sReq
    cxl.req.bits.addr := line
    cxl.req.bits.tag  := 0.U
    when (cxl.req.fire) { state := sWaitDrs }

    cxl.rwd.valid     := state === sRwd
    cxl.rwd.bits.addr := line
    cxl.rwd.bits.tag  := 0.U
    cxl.rwd.bits.data := buffer.asUInt // beat 0 = lowest bytes, little endian like TileLink
    when (cxl.rwd.fire) { state := sWaitNdr }

    // ---- CXL responses
    cxl.drs.ready := state === sWaitDrs
    when (cxl.drs.fire) {
      buffer := cxl.drs.bits.data.asTypeOf(buffer)
      state  := sRespData
    }
    cxl.ndr.ready := state === sWaitNdr
    when (cxl.ndr.fire) { state := sRespAck }

    // ---- D: AccessAckData as 8 beats, or one AccessAck
    val (_, dLast, _, dBeat) = edge.count(in.d)
    in.d.valid := state === sRespData || state === sRespAck
    in.d.bits  := Mux(state === sRespData,
      edge.AccessAck(source, size, buffer(dBeat)),
      edge.AccessAck(source, size))
    when (in.d.fire && dLast) { state := sIdle }
  }
}
