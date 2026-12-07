package chipyard.example.cxl

import chisel3._

import org.chipsalliance.cde.config.{Config, Field, Parameters}
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.AddressSet
import freechips.rocketchip.prci.{ClockSinkDomain, ClockSinkParameters}
import freechips.rocketchip.subsystem.{BaseSubsystem, CBUS, SBUS}
import freechips.rocketchip.tilelink._
import chipyard.example.cxl.home.{CacheParameters, InclusiveCache, InclusiveCacheControlParameters, InclusiveCacheMicroParameters}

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
  * @param exportPort  false: the home's memory is the CXL bridge + device model inside the chip.
  *                    true:  the home's outer side leaves the chip as a TileLink port, for a memory
  *                    shared between chips in the test harness (see CXLSharedMem.scala)
  * @param trackers    with exportPort: how many requests the shared memory handles at once
  */
case class CXLMemParams(
  base: BigInt = BigInt("100000000", 16),
  size: BigInt = 64 << 10,
  homeWays: Int = 4,
  homeSets: Int = 64,
  ctrlAddress: BigInt = 0x2011000,
  tapAddress: BigInt = 0x2012000,
  exportPort: Boolean = false,
  trackers: Int = 4)

/** None = no CXL window. WithCXLMem sets it. */
case object CXLMemKey extends Field[Option[CXLMemParams]](None)

// ---------------------------------------------------------------------------------------------
// The hardware
// ---------------------------------------------------------------------------------------------

/** Everything for the CXL window, in its own clock domain (clocked by the SBUS, see CanHaveCXLMem).
  *
  *   SBUS -> cache (the home) -> cork -> tap -> bridge ==CXL-lite==> device model
  *   SBUS -> cache (the home) -> outNode, out of the chip         (exportPort = true)
  *
  * Unlike the main L2 (WithInclusiveCache) there is no skipMMIO filter and no extra buffers:
  * the crossbar routes by address and the window is cacheable (ARWXC), so the dcache's MMIO
  * port never sends anything here; the buffers only help timing.
  */
class CXLMem(params: CXLMemParams, blockBytes: Int, beatBytes: Int, ctrlBeatBytes: Int)(implicit p: Parameters)
    extends ClockSinkDomain(ClockSinkParameters(name = Some("cxl_mem"))) {

  // The home: our copy of the InclusiveCache (it can give lines back when probed from outside),
  // like the main L2 but small, with its control registers on.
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

  // The home's outer side, for the port out of the chip (connected by WithCXLMemPunchthrough)
  val outNode = cache.node

  // Otherwise: the memory is in the chip
  val tap = if (params.exportPort) None else {
    // TileLink -> CXL-lite, with the device model behind it (replaces the TLRAM + fragmenter)
    val bridge = LazyModule(new CXLBridge(AddressSet(params.base, params.size - 1), blockBytes, beatBytes))

    // Ends the coherence protocol: Acquire -> Get, ReleaseData -> PutFull (and the answers back)
    val cork = LazyModule(new TLCacheCork)

    // Watches what goes to the "device": whole 64 B Get / PutFull, like CXL.mem MemRd / MemWr
    val tap = LazyModule(new CXLTap(params.tapAddress, ctrlBeatBytes))

    bridge.node := tap.node := cork.node := cache.node
    Some(tap)
  }

  // The entry point the SBUS connects to: now the cache
  val node = cache.node

  // The entry point for the control registers (flush etc.); CanHaveCXLMem connects the CBUS here
  val ctrlNode = cache.ctrls.head.ctrlnode

  // The entry point for the tap's counters, also connected to the CBUS (if there is a tap)
  val tapNode = tap.map(_.ctrlNode)

  override lazy val desiredName = "CXLMem"
}

// ---------------------------------------------------------------------------------------------
// Attaching it to the subsystem
// ---------------------------------------------------------------------------------------------

/** Mixed into DigitalTop: builds the CXL window if CXLMemKey is set.
  *
  * (Steps 1-5 attached it with a SubsystemInjector instead. A trait is needed once the window has a
  * port out of the chip: IOBinders find a system's ports through its traits.)
  */
trait CanHaveCXLMem { this: BaseSubsystem =>
  val cxlMem: Option[CXLMem] = p(CXLMemKey).map { params =>
    val sbus = locateTLBusWrapper(SBUS)
    val cbus = locateTLBusWrapper(CBUS)
    val cxl = LazyModule(new CXLMem(params, sbus.blockBytes, sbus.beatBytes, cbus.beatBytes)).suggestName("cxl_mem")
    cxl.clockNode := sbus.fixedClockNode           // run on the SBUS clock: no clock crossing
    sbus.coupleTo("cxl_mem") { cxl.node := _ }     // a new arm of the SBUS crossbar

    // Control registers on the CBUS, like the main L2's. Registers take single beats only, so a
    // fragmenter splits any bursts. No clock crossing (the main L2 does the same, NoCrossing).
    cbus.coupleTo("cxl_mem_ctrl") { cxl.ctrlNode := TLFragmenter(cbus.beatBytes, cbus.blockBytes) := _ }
    // Same for the tap's counters
    cxl.tapNode.foreach { tapNode =>
      cbus.coupleTo("cxl_tap_ctrl") { tapNode := TLFragmenter(cbus.beatBytes, cbus.blockBytes) := _ }
    }
    cxl
  }
}

// ---------------------------------------------------------------------------------------------
// Config fragment
// ---------------------------------------------------------------------------------------------

class WithCXLMem(params: CXLMemParams = CXLMemParams()) extends Config(
  new WithCXLMemPunchthrough ++ // only does something if params.exportPort
  new Config((site, here, up) => {
    case CXLMemKey => Some(params)
  }))
