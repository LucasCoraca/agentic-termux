partdown 3
assembly "Brake pedal" {
  use base = part("base.part")
  use arm = part("arm.part")
  use axle = part("axle.part")
  use coil = part("spring.part")
  joint pivot = revolute(base.pivot, arm.pivot, limit: -14 deg..0 deg, at: 0 deg)
  joint pin = fixed(base.pivot, axle.middle)
  joint stand = fixed(base.seat, coil.foot)
  check no_collisions(until: [[arm, coil]])
  check clearance(base, arm) >= 0.3 mm
}
