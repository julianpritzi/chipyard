package chipyard.example.cxl

import chisel3._
import chisel3.util._

/** A simplified CXL.mem link ("CXL-lite"): fixed format, point to point, so no diplomacy.
  *
  * Each message is one transfer (no beats): data is a whole 64 B line. Each channel carries only
  * one message type for now, so there is no opcode field yet.
  *
  * @param addrBits line address width: CXL sends address bits [51:6], i.e. 46 bits
  * @param tagBits  width of the tag that matches a response to its request (CXL: 16)
  * @param dataBits one cache line, 64 B
  */
case class CXLLinkParams(addrBits: Int = 46, tagBits: Int = 16, dataBits: Int = 512)

/** M2S Req: MemRd. `addr` is a line address inside the device (DPA >> 6). */
class CXLM2SReq(p: CXLLinkParams) extends Bundle {
  val addr = UInt(p.addrBits.W)
  val tag  = UInt(p.tagBits.W)
}

/** M2S RwD (request with data): MemWr of a whole line. */
class CXLM2SRwD(p: CXLLinkParams) extends Bundle {
  val addr = UInt(p.addrBits.W)
  val tag  = UInt(p.tagBits.W)
  val data = UInt(p.dataBits.W)
}

/** S2M NDR (no data response): Cmp, the write is done. */
class CXLS2MNDR(p: CXLLinkParams) extends Bundle {
  val tag = UInt(p.tagBits.W)
}

/** S2M DRS (data response): MemData, the answer to a MemRd. */
class CXLS2MDRS(p: CXLLinkParams) extends Bundle {
  val tag  = UInt(p.tagBits.W)
  val data = UInt(p.dataBits.W)
}

/** The link as seen from the host. The device uses Flipped(new CXLMemPort(p)). */
class CXLMemPort(p: CXLLinkParams) extends Bundle {
  val req = Decoupled(new CXLM2SReq(p))          // host -> device
  val rwd = Decoupled(new CXLM2SRwD(p))          // host -> device
  val ndr = Flipped(Decoupled(new CXLS2MNDR(p))) // device -> host
  val drs = Flipped(Decoupled(new CXLS2MDRS(p))) // device -> host
}
