package chipyard.example.cxl

import chisel3._
import chisel3.util._
import chisel3.reflect.DataMirror

import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.{DisableMonitors, ValName}
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.{AddressSet, IdRange, RegionType, TransferSizes}
import freechips.rocketchip.prci.{ClockSinkNode, ClockSinkParameters}
import freechips.rocketchip.resources.MemoryDevice
import freechips.rocketchip.subsystem.{HasTileLinkLocations, SBUS}
import freechips.rocketchip.tilelink._
import freechips.rocketchip.util.ResetCatchAndSync
import testchipip.util.ClockedIO
import chipyard.iobinders.{GetSystemParameters, OverrideLazyIOBinder, Port}
import chipyard.iobinders.IOBinderTypes.IOBinderTuple
import chipyard.harness.{HasHarnessInstantiators, MultiHarnessBinder}

// =================================================================================================
// Several hosts share one coherent "CXL memory" in the test harness.
//
//   host 0: cores + L1 -> SBUS -> home ─ port ─┐
//                                              ├─> delay -> xbar -> TLBroadcast -> RAM   (harness)
//   host 1: cores + L1 -> SBUS -> home ─ port ─┘
//
// The CXL link is abstracted as a plain TileLink connection plus a fixed delay. In a real system the
// delay would be the host's TL->CXL converter, the link, and the device's CXL->TL converter.
// TLBroadcast plays the device: when one host wants a line, it probes the others (back-invalidation).
// =================================================================================================

// -------------------------------------------------------------------------------------------------
// Chip side: the home's outer side becomes a port of the chip
// -------------------------------------------------------------------------------------------------

/** The port, as the test harness sees it. `edge` describes the chip's side of the connection. */
case class CXLSharedMemPort(val getIO: () => ClockedIO[TLBundle], val edge: TLEdgeIn)
  extends Port[ClockedIO[TLBundle]]

/** Brings the home's outer side to the top of the chip (only if CXLMemParams.exportPort). */
class WithCXLMemPunchthrough extends OverrideLazyIOBinder({
  (system: CanHaveCXLMem) => {
    implicit val p: Parameters = GetSystemParameters(system)
    val ports = system.cxlMem.filter(_ => p(CXLMemKey).get.exportPort).map { cxl =>
      val params = p(CXLMemKey).get
      val sbus = system.asInstanceOf[HasTileLinkLocations].locateTLBusWrapper(SBUS)

      // What the home sees behind the port: a memory that may probe it (TRACKED).
      // The memory in the harness must offer at least this; CXLSharedMemory checks that.
      val portNode = TLManagerNode(Seq(TLSlavePortParameters.v1(
        managers = Seq(TLSlaveParameters.v1(
          address          = Seq(AddressSet(params.base, params.size - 1)),
          resources        = (new MemoryDevice).reg("mem"),
          regionType       = RegionType.TRACKED,
          executable       = true,
          supportsAcquireT = TransferSizes(sbus.blockBytes, sbus.blockBytes),
          supportsAcquireB = TransferSizes(sbus.blockBytes, sbus.blockBytes))),
        beatBytes  = sbus.beatBytes,
        endSinkId  = params.trackers,
        minLatency = 1)))
      // No monitors: ChipTop has no implicit clock for them (same as Chipyard's TL memory port)
      DisableMonitors { implicit p => portNode := cxl.outNode }

      // The port carries the clock of the SBUS, which the home runs on
      val clockSink = ClockSinkNode(Seq(ClockSinkParameters()))
      clockSink := sbus.fixedClockNode

      InModuleBody {
        val (bundle, edge) = portNode.in.head
        val io = IO(new ClockedIO(DataMirror.internal.chiselTypeClone[TLBundle](bundle))).suggestName("cxl_shared_mem")
        io.bits <> bundle
        io.clock := clockSink.in.head._1.clock
        (Seq(CXLSharedMemPort(() => io, edge)), Nil): IOBinderTuple
      }
    }
    ports.getOrElse(InModuleBody { (Nil, Nil): IOBinderTuple })
  }
})

// -------------------------------------------------------------------------------------------------
// Harness side: the shared memory
// -------------------------------------------------------------------------------------------------

/** The shared memory, with one TileLink port per host.
  *
  * @param hosts  the chips' edges (from CXLSharedMemPort.edge), one per host
  * @param delay  cycles added in each direction between a host and the memory
  */
class CXLSharedMemory(hosts: Seq[TLEdgeIn], delay: Int)(implicit p: Parameters) extends LazyModule {
  require(hosts.nonEmpty)
  val chip       = hosts.head.manager // what the hosts expect (all the same)
  val window     = chip.managers.flatMap(_.address)
  val beatBytes  = chip.beatBytes
  val blockBytes = chip.managers.head.supportsAcquireB.max
  require(window.size == 1, s"one address window expected, got $window")

  // One client per host, with the host's IDs (the xbar keeps them apart)
  val clients   = hosts.map(e => TLClientNode(Seq(e.client)))
  val xbar      = LazyModule(new TLXbar)
  val broadcast = LazyModule(new TLBroadcast(TLBroadcastParams(blockBytes, numTrackers = chip.endSinkId)))
  val ram       = LazyModule(new TLRAM(window.head, beatBytes = beatBytes))

  ram.node := TLFragmenter(beatBytes, blockBytes) := TLNoMinLatency() := broadcast.node := xbar.node
  clients.foreach { c => xbar.node := TLFixedDelay(delay) := TLReleaseIds() := c }

  // One TileLink port per host, named host_0, host_1, ...
  val ios = InModuleBody { clients.zipWithIndex.map { case (c, i) => c.makeIOs()(ValName(s"host_$i")).head } }

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    // The harness edge must have exactly the wires of the chip's port
    clients.zip(hosts).zipWithIndex.foreach { case ((c, h), i) =>
      val here = c.out.head._2
      require(here.bundle == h.bundle,
        s"host $i: shared memory and chip disagree on the TileLink wires\n  memory: ${here.bundle}\n  chip:   ${h.bundle}")
      require(here.manager.endSinkId <= h.manager.endSinkId)
      require(here.manager.managers.forall(m => m.supportsAcquireB.contains(h.manager.managers.head.supportsAcquireB)))
    }
  }
}

/** Connects the CXL port of chip 0 and chip 1 to one shared memory in the harness.
  * Both chips must run at the same frequency: the memory runs on chip 0's port clock.
  */
class WithCXLSharedMemory(delayCycles: Int = 0) extends MultiHarnessBinder(
  0, 1,
  (p0: CXLSharedMemPort) => true,
  (p1: CXLSharedMemPort) => true,
  (th: HasHarnessInstantiators, p0: CXLSharedMemPort, p1: CXLSharedMemPort) => {
    val mem = LazyModule(new CXLSharedMemory(Seq(p0.edge, p1.edge), delayCycles)(Parameters.empty))
    val clock = p0.io.clock
    withClockAndReset(clock, ResetCatchAndSync(clock, th.harnessBinderReset.asBool)) {
      Module(mem.module)
    }
    mem.ios.getWrappedValue(0) <> p0.io.bits
    mem.ios.getWrappedValue(1) <> p1.io.bits
  }
)

// -------------------------------------------------------------------------------------------------
// Helpers
// -------------------------------------------------------------------------------------------------

/** Every message takes exactly `cycles` more cycles, in both directions. Throughput is unchanged
  * (one beat per cycle per channel), so this models distance, not a slower link.
  */
class TLFixedDelay(cycles: Int)(implicit p: Parameters) extends LazyModule {
  require(cycles >= 0)
  val node = TLAdapterNode(
    clientFn  = cp => cp.v1copy(minLatency = cp.minLatency + cycles),
    managerFn = mp => mp.v1copy(minLatency = mp.minLatency + cycles))

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    (node.in zip node.out).foreach { case ((in, edgeIn), (out, _)) =>
      out.a <> DelayLine(in.a, cycles)
      in.d  <> DelayLine(out.d, cycles)
      if (edgeIn.client.anySupportProbe && edgeIn.manager.anySupportAcquireB) {
        in.b  <> DelayLine(out.b, cycles)
        out.c <> DelayLine(in.c, cycles)
        out.e <> DelayLine(in.e, cycles)
      } else {
        in.b.valid := false.B; in.b.bits := DontCare; out.b.ready := true.B
        out.c.valid := false.B; out.c.bits := DontCare; in.c.ready := true.B
        out.e.valid := false.B; out.e.bits := DontCare; in.e.ready := true.B
      }
    }
  }
}

object TLFixedDelay {
  def apply(cycles: Int)(implicit p: Parameters): TLNode = LazyModule(new TLFixedDelay(cycles)).node
}

/** A queue in which every entry waits `cycles` cycles before it may leave. */
class DelayLine[T <: Data](gen: T, cycles: Int) extends Module {
  val io = IO(new Bundle {
    val enq = Flipped(Decoupled(gen))
    val deq = Decoupled(gen)
  })
  class Entry extends Bundle {
    val bits = gen.cloneType
    val due  = UInt(32.W)
  }
  val now = RegInit(0.U(32.W))
  now := now + 1.U

  // cycles + 2 entries: enough to accept one beat per cycle while the oldest is still waiting
  val q = Module(new Queue(new Entry, cycles + 2))
  q.io.enq.valid     := io.enq.valid
  q.io.enq.bits.bits := io.enq.bits
  q.io.enq.bits.due  := now + cycles.U
  io.enq.ready       := q.io.enq.ready

  val ripe = (now - q.io.deq.bits.due).asSInt >= 0.S // works across the wrap-around of `now`
  io.deq.valid := q.io.deq.valid && ripe
  io.deq.bits  := q.io.deq.bits.bits
  q.io.deq.ready := io.deq.ready && ripe
}

object DelayLine {
  def apply[T <: Data](in: DecoupledIO[T], cycles: Int): DecoupledIO[T] = {
    if (cycles == 0) in else {
      val line = Module(new DelayLine(chiselTypeOf(in.bits), cycles))
      line.io.enq <> in
      line.io.deq
    }
  }
}

/** Gives write-backs (Release) their own IDs. A home may use one ID for an Acquire and a Release at the
  * same time. That is legal, but TLBroadcast can turn both into requests with the same ID.
  */
class TLReleaseIds(implicit p: Parameters) extends LazyModule {
  def offset(ids: Int) = 1 << log2Ceil(ids) // one extra ID bit, set for a Release
  val node = TLAdapterNode(clientFn = { cp =>
    require (cp.clients.size == 1, s"TLReleaseIds expects one client (a home), got ${cp.clients.map(_.name)}")
    cp.v1copy(clients = cp.clients.map(c => c.v1copy(sourceId = IdRange(0, 2 * offset(cp.endSourceId)))))
  })

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    (node.in zip node.out).foreach { case ((in, edgeIn), (out, _)) =>
      out <> in
      val isRelease = in.c.bits.opcode === TLMessages.Release || in.c.bits.opcode === TLMessages.ReleaseData
      out.c.bits.source := in.c.bits.source | Mux(isRelease, offset(edgeIn.client.endSourceId).U, 0.U)
      in.d.bits.source  := out.d.bits.source // narrower: drops the extra bit again
    }
  }
}

object TLReleaseIds {
  def apply()(implicit p: Parameters): TLNode = LazyModule(new TLReleaseIds).node
}

/** TLBroadcast passes on the RAM's "answers take at least 1 cycle", but acknowledges a Release in the
  * same cycle. This promises 0 cycles instead, so the protocol checkers don't complain.
  */
class TLNoMinLatency(implicit p: Parameters) extends LazyModule {
  val node = TLAdapterNode(managerFn = _.v1copy(minLatency = 0))
  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    (node.in zip node.out).foreach { case ((in, _), (out, _)) => out <> in }
  }
}

object TLNoMinLatency {
  def apply()(implicit p: Parameters): TLNode = LazyModule(new TLNoMinLatency).node
}
