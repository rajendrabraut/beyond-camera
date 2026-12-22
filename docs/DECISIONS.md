# Decisions

- **2026-12-22** Own grain filter in plain Kotlin instead of an image library: no new dependency, unit testable.
- **2026-12-22** Prefer 15 fps over slower ranges in dim light: a darker frame can be brightened, a smeared one can't be fixed.
- **2026-12-22** Released as 1.1.1.0, code 11001000. The documented formula used b*100000, but 1.1.0.0 shipped as
  11000000, so following it would have produced codes that phones reject as downgrades. It is now b*1000000.
