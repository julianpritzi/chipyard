package chipyard

import org.chipsalliance.cde.config.{Config}

// ---------------------------------------------------------------------
// Configs for the toy CXL.mem bridge (see chipyard.example.cxl)
// ---------------------------------------------------------------------

// RocketConfig + a CXL memory window at 0x1_0000_0000 with its own home on the SBUS
class CXLRocketConfig extends Config(
  new chipyard.example.cxl.WithCXLMem ++
  new RocketConfig)
