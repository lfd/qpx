// SPDX-License-Identifier: GPL-2.0-only
// The simulated flux line; it drives a qubit's Z bias or a coupler's.

package qpx.awg

class SimFlux(slot : SimFluxSlot, index : Int) extends SimBackend(slot, index)
