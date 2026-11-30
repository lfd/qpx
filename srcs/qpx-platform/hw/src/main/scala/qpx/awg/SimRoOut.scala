// SPDX-License-Identifier: GPL-2.0-only
// The simulated readout drive: one slot serves a whole feedline, so a played
// pulse stands for up to `slot.tones` simultaneous resonator probes.

package qpx.awg

class SimRoOut(slot : SimRoOutSlot, index : Int) extends SimBackend(slot, index)
