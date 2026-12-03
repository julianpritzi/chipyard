package chipyard.example.cxl

import chisel3._

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.AddressSet
import freechips.rocketchip.regmapper.RegField
import freechips.rocketchip.resources.SimpleDevice
import freechips.rocketchip.tilelink._

/** A pass-through that sits on a TileLink edge and counts the traffic.
  *
  * Diplomacy phase: a TLAdapterNode with the default (identity) functions, so the parameters
  * pass through unchanged in both directions.
  * Module phase: we connect out to in ourselves, which leaves room for our own logic.
  *
  * The counters are readable through a second node, a 4 KiB register block:
  *   +0x00 reads:  Gets sent to the device
  *   +0x08 writes: writes the device has acknowledged
  *
  * @param ctrlAddress   base of the register block
  * @param ctrlBeatBytes width of the bus the register block hangs off (the CBUS)
  */
class CXLTap(ctrlAddress: BigInt, ctrlBeatBytes: Int)(implicit p: Parameters) extends LazyModule {
  val node = TLAdapterNode()

  // The name shows up in the address map and the device tree
  val device = new SimpleDevice("cxl-tap", Seq("chipyard,cxl-tap"))
  val ctrlNode = TLRegisterNode(
    address = Seq(AddressSet(ctrlAddress, 0x1000 - 1)),
    device = device,
    beatBytes = ctrlBeatBytes)

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    // Exactly one edge goes through the tap
    val (in, _)  = node.in.head
    val (out, _) = node.out.head

    out <> in // after the cork there is no B/C/E, so this connects A (in -> out) and D (out -> in)

    // Both are single-beat messages (no data), so "+1 per fire" counts messages, not beats.
    // The opcode only means something together with its channel: 0 is PutFullData on A
    // but AccessAck on D.
    val reads  = RegInit(0.U(64.W)) // Gets sent to the device
    val writes = RegInit(0.U(64.W)) // writes the device has acknowledged
    when (in.a.fire && in.a.bits.opcode === TLMessages.Get)       { reads  := reads  + 1.U }
    when (in.d.fire && in.d.bits.opcode === TLMessages.AccessAck) { writes := writes + 1.U }

    // Read-only registers: software can read the counters, but nothing can write them
    ctrlNode.regmap(
      0x00 -> Seq(RegField.r(64, reads)),
      0x08 -> Seq(RegField.r(64, writes)))
  }
}
