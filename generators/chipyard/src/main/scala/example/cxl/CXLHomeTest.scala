package chipyard.example.cxl

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.{AddressSet, IdRange, TransferSizes}
import freechips.rocketchip.subsystem.BaseSubsystemConfig
import freechips.rocketchip.tilelink._
import freechips.rocketchip.unittest._
import chipyard.example.cxl.home._

/** Gives write-backs (Release) their own IDs. A home may use one ID for an Acquire and a Release at the
  * same time. That is legal, but TLBroadcast can turn both into requests with the same ID.
  */
class ReleaseIds(implicit p: Parameters) extends LazyModule {
  def offset(ids: Int) = 1 << log2Ceil(ids) // one extra ID bit, set for a Release
  val node = TLAdapterNode(clientFn = { cp =>
    require (cp.clients.size == 1)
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

/** Two homes share one memory. No cores and no CXL: TLBroadcast plays the shared device, because
  * it already asks one home to give a line back (a probe) when the other home wants it.
  *
  *   fuzzer 0 -> model 0 -> (L1) -> home 0 -+
  *                                          +-> xbar -> TLBroadcast -> RAM
  *   fuzzer 1 -> model 1 -> (L1) -> home 1 -+
  *
  * The L1 is optional. With it, the newest version of a line may be above the home, so the home has
  * to get it from there before it can answer a probe. (It is just a smaller copy of the home.)
  *
  * A fuzzer sends random reads and writes; its model remembers what was written and checks every
  * read. A model only sees its own fuzzer, so the two must never write the same bytes: fuzzer 0
  * writes the even 8-byte words and fuzzer 1 the odd ones. Each line holds words of both, so the
  * homes keep taking lines from each other, and a write that gets lost on the way shows up as a
  * wrong read.
  */
class CXLHomePair(txns: Int, withL1: Boolean)(implicit p: Parameters) extends LazyModule {
  val blockBytes = 64
  val beatBytes  = 8
  val window     = AddressSet(0x0, 0x3ff) // 16 lines: few, so that the homes collide a lot

  val xbar      = LazyModule(new TLXbar)
  val broadcast = LazyModule(new TLBroadcast(blockBytes))
  val ram       = LazyModule(new TLRAM(window, beatBytes = beatBytes))
  val watch     = TLIdentityNode() // no hardware: lets this module see the wires, to count probes

  // TLBroadcast passes on the RAM's "answers take at least 1 cycle", but acknowledges a Release in
  // the same cycle. Promise 0 cycles instead, or the protocol checkers complain.
  val noMinLatency = TLAdapterNode(managerFn = _.v1copy(minLatency = 0))

  ram.node := TLFragmenter(beatBytes, blockBytes) := noMinLatency := broadcast.node := watch := xbar.node

  val fuzzers = Seq.tabulate(2) { i =>
    val home = LazyModule(new InclusiveCache(
      // 8 lines: half of the window, so there are also normal evictions
      CacheParameters(level = 2, ways = 2, sets = 4, blockBytes, beatBytes, hintsSkipProbe = false),
      InclusiveCacheMicroParameters(writeBytes = 8)))

    val words = AddressSet(window.base + i * 8, window.mask & ~BigInt(8)) // even or odd 8-byte words
    val fuzz  = LazyModule(new TLFuzzer(txns, overrideAddress = Some(words)))
    val model = LazyModule(new TLRAMModel(s"CXLHomePair$i"))

    // Reads may cover a whole line, writes only one word (else they hit the other fuzzer's words)
    val word = TransferSizes(1, 8)
    val smallWrites = TLFilter(mfilter = m => Some(m.v1copy(
      supportsPutFull    = m.supportsPutFull.intersect(word),
      supportsPutPartial = m.supportsPutPartial.intersect(word),
      supportsArithmetic = m.supportsArithmetic.intersect(word),
      supportsLogical    = m.supportsLogical.intersect(word))))

    val releaseIds = LazyModule(new ReleaseIds)
    xbar.node := releaseIds.node := TLDelayer(0.1) := home.node
    if (withL1) {
      val l1 = LazyModule(new InclusiveCache(
        CacheParameters(level = 1, ways = 2, sets = 2, blockBytes, beatBytes, hintsSkipProbe = false),
        InclusiveCacheMicroParameters(writeBytes = 8)))
      home.node := TLDelayer(0.1) := l1.node := smallWrites := model.node := fuzz.node
    } else {
      home.node := smallWrites := model.node := fuzz.node
    }
    fuzz
  }

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) with UnitTestModule {
    io.finished := fuzzers.map(_.module.io.finished).reduce(_ && _)
    (noMinLatency.out zip noMinLatency.in).foreach { case ((out, _), (in, _)) => out <> in }

    // So that a pass also shows that lines really moved between the homes
    val (wires, _) = watch.in.head
    val probes  = RegInit(0.U(32.W))
    val answers = RegInit(0.U(32.W))
    val isAnswer = wires.c.bits.opcode === TLMessages.ProbeAck || wires.c.bits.opcode === TLMessages.ProbeAckData
    val (_, cLast, _) = watch.in.head._2.firstlast(wires.c)
    when (wires.b.fire) { probes := probes + 1.U }
    when (wires.c.fire && cLast && isAnswer) { answers := answers + 1.U }

    val cycle = RegInit(0.U(32.W))
    cycle := cycle + 1.U
    when (cycle(12, 0) === 0.U || (io.finished && !RegNext(io.finished, false.B))) {
      printf(s"withL1=$withL1 " + "cycle %d: finished=%d probes=%d answers=%d\n", cycle, io.finished, probes, answers)
    }
  }
}

class CXLHomePairTest(txns: Int, withL1: Boolean, timeout: Int)(implicit p: Parameters) extends UnitTest(timeout) {
  val dut = Module(LazyModule(new CXLHomePair(txns, withL1)).module)
  io.finished := dut.io.finished
  dut.io.start := io.start
}

class WithCXLHomeUnitTests extends Config((site, here, up) => {
  case UnitTests => (q: Parameters) => {
    implicit val p = q
    Seq(false, true).map { withL1 => Module(new CXLHomePairTest(txns = 5000, withL1, timeout = 500000)) }
  }
})

class CXLHomeUnitTestConfig extends Config(new WithCXLHomeUnitTests ++ new BaseSubsystemConfig)
