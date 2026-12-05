# JoyLive Agent

Microservice traffic governance framework providing multi-active routing, lane isolation, and flow control via bytecode enhancement.

## Language

### Circuit Breaking

**Circuit Break Policy**:
A declarative rule configuring failure/slow-call thresholds, open duration, half-open probe allowance, recovery ramp, and optional degrade response at the `SERVICE`, `API`, or `INSTANCE` level.
_Avoid_: Fuse config, breaker rule

**Circuit Breaker Coordinator**:
The unified governance unit that evaluates multi-level circuit break policies, manages instance quarantine and protection mode, and coordinates permit acquisition, rollback, recovery ramps, and outcome recording.
_Avoid_: Breaker manager, fuse filter

**Quarantine**:
The set of endpoints currently in the `OPEN` phase for an `INSTANCE`-level circuit break policy and temporarily excluded from candidate selection.
_Avoid_: Blocked list, inspectors map, broken pool

**Protection Mode**:
A safeguard for `INSTANCE`-level circuit break policies that activates when quarantining another endpoint (or keeping current endpoints quarantined) would breach the `outlierMaxPercent` cap, preventing cascading overload across remaining healthy endpoints.
_Avoid_: Fuse protection, fallback mode

**Recovery Ramp**:
The post-`HALF_OPEN` warm-up phase during `recoveryDuration` in which traffic to a recovered service, API, or endpoint is gradually restored according to a rising ratio.
_Avoid_: Slow start, warmup ratio
