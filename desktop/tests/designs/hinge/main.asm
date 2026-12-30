partdown 3
assembly "Hinge" {
  use base = part("base.part")
  use lever = part("lever.part", length: 70 mm)
  joint pivot = revolute(base.pivot, lever.pivot, limit: -60..90 deg, at: 0 deg)
  check no_collisions()
  check clearance(base, lever) >= 0.4 mm
  check mass < 200 g
}
