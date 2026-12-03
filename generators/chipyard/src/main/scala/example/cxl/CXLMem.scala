package chipyard.example.cxl

import chisel3._

import org.chipsalliance.cde.config.{Config, Field, Parameters}
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.AddressSet
import freechips.rocketchip.prci.{ClockSinkDomain, ClockSinkParameters}
import freechips.rocketchip.subsystem.{CBUS, SBUS}
import freechips.rocketchip.tilelink._
import sifive.blocks.inclusivecache.{CacheParameters, InclusiveCache, InclusiveCacheControlParameters, InclusiveCacheMicroParameters}
import testchipip.soc.{SubsystemInjector, SubsystemInjectorKey}

// ---------------------------------------------------------------------------------------------
// Parameters + key
// ---------------------------------------------------------------------------------------------

/** The CXL memory window ("HDM" = host-managed device memory).
  *
  * @param base     start of the window. Default 0x1_0000_0000: above DRAM (0x8000_0000 + 256 MiB)
  * @param size     size of the window (power of two, base must be aligned to it)
  * @param homeWays associativity of the home cache
  * @param homeSets sets of the home cache: capacity = ways * sets * 64 B (default 16 KiB)
  * @param ctrlAddress base of the home's 4 KiB control block (flush registers), on the CBUS.
  *                    Default: right after the main L2's control block at 0x2010000
  * @param tapAddress  base of the tap's 4 KiB counter block, on the CBUS. Default: right after ours
  */
case class CXLMemParams(
  base: BigInt = BigInt("100000000", 16),
  size: BigInt = 64 << 10,
  homeWays: Int = 4,
  homeSets: Int = 64,
  ctrlAddress: BigInt = 0x2011000,
  tapAddress: BigInt = 0x2012000)

/** None = no CXL window. WithCXLMem sets it. */
case object CXLMemKey extends Field[Option[CXLMemParams]](None)

// ---------------------------------------------------------------------------------------------
// The hardware
// ---------------------------------------------------------------------------------------------

/** Everything for the CXL window, in its own clock domain (clocked by the SBUS, see the injector).
  *
  *   SBUS -> cache (the home) -> cork -> tap -> bridge ==CXL-lite==> device model
  *
  * Unlike the main L2 (WithInclusiveCache) there is no skipMMIO filter and no extra buffers:
  * the crossbar routes by address and the window is cacheable (ARWXC), so the dcache's MMIO
  * port never sends anything here; the buffers only help timing.
  */
class CXLMem(params: CXLMemParams, blockBytes: Int, beatBytes: Int, ctrlBeatBytes: Int)(implicit p: Parameters)
    extends ClockSinkDomain(ClockSinkParameters(name = Some("cxl_mem"))) {

  // The home: a stock InclusiveCache, like the main L2 but small, with its control registers on.
  val cache = LazyModule(new InclusiveCache(
    CacheParameters(
      level = 2,
      ways = params.homeWays,
      sets = params.homeSets,
      blockBytes = blockBytes,
      beatBytes = beatBytes,
      hintsSkipProbe = false),
    InclusiveCacheMicroParameters(writeBytes = 8), // same as the main L2
    control = Some(InclusiveCacheControlParameters(
      address = params.ctrlAddress,
      beatBytes = ctrlBeatBytes,   // width of the bus the registers hang off (the CBUS)
      bankedControl = false))))

  // TileLink -> CXL-lite, with the device model behind it (replaces the TLRAM + fragmenter)
  val bridge = LazyModule(new CXLBridge(AddressSet(params.base, params.size - 1), blockBytes, beatBytes))

  // Ends the coherence protocol: Acquire -> Get, ReleaseData -> PutFull (and the answers back)
  val cork = LazyModule(new TLCacheCork)

  // Watches what goes to the "device": whole 64 B Get / PutFull, like CXL.mem MemRd / MemWr
  val tap = LazyModule(new CXLTap(params.tapAddress, ctrlBeatBytes))

  bridge.node := tap.node := cork.node := cache.node

  // The entry point the SBUS connects to: now the cache
  val node = cache.node

  // The entry point for the control registers (flush etc.); the injector connects the CBUS here
  val ctrlNode = cache.ctrls.head.ctrlnode

  // The entry point for the tap's counters, also connected to the CBUS by the injector
  val tapNode = tap.ctrlNode

  override lazy val desiredName = "CXLMem"
}

// ---------------------------------------------------------------------------------------------
// Attaching it to the subsystem
// ---------------------------------------------------------------------------------------------

/** Runs while the subsystem is being built (DigitalTop mixes in CanHaveSubsystemInjectors). */
case object CXLMemInjector extends SubsystemInjector((_p, subsystem) => {
  implicit val p: Parameters = _p
  p(CXLMemKey).foreach { params =>
    val sbus = subsystem.locateTLBusWrapper(SBUS)
    val cbus = subsystem.locateTLBusWrapper(CBUS)
    val cxl = LazyModule(new CXLMem(params, sbus.blockBytes, sbus.beatBytes, cbus.beatBytes)).suggestName("cxl_mem")
    cxl.clockNode := sbus.fixedClockNode           // run on the SBUS clock: no clock crossing
    sbus.coupleTo("cxl_mem") { cxl.node := _ }     // a new arm of the SBUS crossbar

    // Control registers on the CBUS, like the main L2's. Registers take single beats only, so a
    // fragmenter splits any bursts. No clock crossing (the main L2 does the same, NoCrossing).
    cbus.coupleTo("cxl_mem_ctrl") { cxl.ctrlNode := TLFragmenter(cbus.beatBytes, cbus.blockBytes) := _ }
    // Same for the tap's counters
    cbus.coupleTo("cxl_tap_ctrl") { cxl.tapNode := TLFragmenter(cbus.beatBytes, cbus.blockBytes) := _ }
  }
})

// ---------------------------------------------------------------------------------------------
// Config fragment
// ---------------------------------------------------------------------------------------------

class WithCXLMem(params: CXLMemParams = CXLMemParams()) extends Config((site, here, up) => {
  case CXLMemKey            => Some(params)
  case SubsystemInjectorKey => up(SubsystemInjectorKey) + CXLMemInjector
})
