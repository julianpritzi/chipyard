package chipyard

import org.chipsalliance.cde.config.{Config}

// ---------------------------------------------------------------------
// Configs for the toy CXL.mem bridge (see chipyard.example.cxl)
// ---------------------------------------------------------------------

// RocketConfig + a CXL memory window at 0x1_0000_0000 with its own home on the SBUS
class CXLRocketConfig extends Config(
  new chipyard.example.cxl.WithCXLMem ++
  new RocketConfig)

// ---------------------------------------------------------------------
// Two hosts sharing one coherent CXL memory (the CXL link is a TileLink port + a delay)
//
//   host 0: cores + L1 -> SBUS -> home ─ port ─┐
//                                              ├─> delay -> TLBroadcast -> RAM   (test harness)
//   host 1: cores + L1 -> SBUS -> home ─ port ─┘
//
// Both hosts see the memory at 0x1_0000_0000 (64 KiB). Each host's chip ID (0 or 1) is readable at
// 0x2000. Change the delay (cycles, each direction) in TwoHostCXLConfig, or derive a new config.
// ---------------------------------------------------------------------

// One host: a normal Rocket chip whose CXL window leaves the chip as a TileLink port.
// Only meant to be used inside a multi-chip config: on its own nothing drives the port.
class CXLHostConfig extends Config(
  new chipyard.example.cxl.WithCXLMem(chipyard.example.cxl.CXLMemParams(exportPort = true)) ++
  new testchipip.soc.WithChipIdPin ++                       // lets software tell the hosts apart
  new RocketConfig)

class TwoHostCXLConfig extends Config(
  new chipyard.harness.WithAbsoluteFreqHarnessClockInstantiator ++
  new chipyard.harness.WithANDSuccessFn ++                  // the sim ends when both hosts are done
  new chipyard.example.cxl.WithCXLSharedMemory(delayCycles = 50) ++
  new chipyard.harness.WithMultiChip(0, new CXLHostConfig) ++
  new chipyard.harness.WithMultiChip(1, new CXLHostConfig))

// The same without delay, to compare against
class TwoHostCXLNoDelayConfig extends Config(
  new chipyard.harness.WithAbsoluteFreqHarnessClockInstantiator ++
  new chipyard.harness.WithANDSuccessFn ++
  new chipyard.example.cxl.WithCXLSharedMemory(delayCycles = 0) ++
  new chipyard.harness.WithMultiChip(0, new CXLHostConfig) ++
  new chipyard.harness.WithMultiChip(1, new CXLHostConfig))
