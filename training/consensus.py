"""CARO layers 4 and 5 on the server: cross-driver corroboration and weighted consensus.

Mirrors the phone's Kotlin implementation (core/.../learn/FiveLayers.kt, predict/Stats.kt) so a
segment's statistics mean the same thing on the phone and in the shared database.
Pure functions only; database I/O lives in nightly.py.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field, replace
from statistics import median

HALF_LIFE_DAYS = 120.0
MODEL_VERSION = "caro-consensus-1"


@dataclass(frozen=True)
class Stat:
    segment_id: str
    day_key: int
    bucket: int
    condition: str
    weight: float = 0.0
    mean_log: float = 0.0
    m2_log: float = 0.0
    journeys: int = 0
    drivers: int = 0
    outliers: int = 0
    updated_ms: int = 0

    @property
    def mean_s(self) -> float:
        return math.exp(self.mean_log)

    @property
    def var_log(self) -> float:
        return self.m2_log / self.weight if self.weight > 1 else float("nan")

    def add(self, time_s: float, w: float, now_ms: int, new_driver: bool) -> "Stat":
        """Weighted Welford update in log space with exponential age decay (same as BucketStat.add)."""
        age_days = 0.0 if self.updated_ms == 0 else max(0.0, (now_ms - self.updated_ms) / 86_400_000)
        decay = math.exp(-math.log(2) * age_days / HALF_LIFE_DAYS)
        w0 = self.weight * decay
        m20 = self.m2_log * decay
        x = math.log(time_s)
        wn = w0 + w
        delta = x - self.mean_log
        mean = x if w0 == 0 else self.mean_log + delta * w / wn
        m2 = m20 + w * delta * (x - mean)
        return replace(self, weight=wn, mean_log=mean, m2_log=m2, journeys=self.journeys + 1,
                       drivers=self.drivers + (1 if new_driver else 0), updated_ms=now_ms)


@dataclass
class Obs:
    id: int
    driver: str
    journey: str
    segment_id: str
    entry_ms: int
    day_key: int
    bucket: int
    condition: str
    normalised_s: float
    base_s: float
    quality: float
    plausibility: str  # phone's Layer-3 verdict: CONSISTENT / UNUSUAL / EXTREME


@dataclass
class Corroboration:
    independent_drivers: int
    agreeing: int

    @property
    def corroborated(self) -> bool:
        return self.agreeing >= 1


def expected_log(stats: list[Stat], bucket: int, base_s: float) -> tuple[float, float]:
    """Expected log time from existing consensus for the slot (+-1 bucket), else the road-type prior."""
    near = [s for s in stats if s.condition == "NORMAL" and min(abs(s.bucket - bucket), 96 - abs(s.bucket - bucket)) <= 1 and s.weight > 0]
    w = sum(s.weight for s in near)
    if w >= 2:
        mu = sum(s.weight * s.mean_log for s in near) / w
        var = sum(s.weight * (0 if math.isnan(s.var_log) else s.var_log) for s in near) / w
        return mu, max(math.sqrt(var), 0.08)
    return math.log(max(1.0, base_s * 1.08)), 0.30


def corroborate(o: Obs, ratio: float, window: list[Obs], ratios: dict[int, float]) -> Corroboration:
    """Layer 4: other drivers on the same segment within 30 min. The same driver never counts as independent."""
    per_driver: dict[str, list[float]] = {}
    for x in window:
        if x.driver == o.driver or x.segment_id != o.segment_id or abs(x.entry_ms - o.entry_ms) > 30 * 60_000:
            continue
        per_driver.setdefault(x.driver, []).append(ratios[x.id])
    agree = 0
    for rs in per_driver.values():
        r = median(rs)
        if (r > 1.3) == (ratio > 1.3) and abs(math.log(r) - math.log(ratio)) < 0.5:
            agree += 1
    return Corroboration(len(per_driver), agree)


def weight_for(o: Obs, z: float, corr: Corroboration) -> tuple[float, str]:
    """Layer 5 weighting: quality x plausibility x corroboration; returns (weight, condition to file under)."""
    plaus = "CONSISTENT" if abs(z) < 2 else "UNUSUAL" if abs(z) < 4 else "EXTREME"
    # Trust the stricter of the phone's and the server's verdicts.
    order = ["CONSISTENT", "UNUSUAL", "EXTREME"]
    plaus = max(plaus, o.plausibility if o.plausibility in order else "CONSISTENT", key=order.index)
    cond = o.condition
    if plaus == "CONSISTENT":
        w = 1.0
    elif plaus == "UNUSUAL":
        w = 0.8 if corr.corroborated else 0.4
    else:
        if corr.agreeing >= 2:
            w = 0.6
        else:
            w, cond = 0.1, "EXCEPTIONAL"
    return w * max(0.05, min(1.0, o.quality)), cond


@dataclass
class RunResult:
    stats: dict[tuple, Stat] = field(default_factory=dict)
    accepted: int = 0
    quarantined: int = 0
    abs_errors: list[float] = field(default_factory=list)   # vs consensus BEFORE this run (temporal holdout)
    pct_errors: list[float] = field(default_factory=list)


def run(observations: list[Obs], existing: dict[tuple, Stat], seen_drivers: set[tuple], now_ms: int) -> RunResult:
    """Folds a batch of observations into consensus. Keys are (segment, day, bucket, condition)."""
    res = RunResult(stats=dict(existing))
    by_seg: dict[str, list[Stat]] = {}
    for s in existing.values():
        by_seg.setdefault(s.segment_id, []).append(s)
    ratios = {}
    for o in observations:
        mu, _ = expected_log(by_seg.get(o.segment_id, []), o.bucket, o.base_s)
        ratios[o.id] = o.normalised_s / math.exp(mu)
    # Repeated trips by one driver in the same slot get diminishing weight (1, 0.7, 0.58, ...).
    repeat_count: dict[tuple, int] = {}
    for o in sorted(observations, key=lambda x: x.entry_ms):
        stats = by_seg.get(o.segment_id, [])
        mu, sd = expected_log(stats, o.bucket, o.base_s)
        pred = math.exp(mu)
        if any(s.weight >= 2 for s in stats):
            res.abs_errors.append(abs(o.normalised_s - pred))
            res.pct_errors.append(abs(o.normalised_s - pred) / o.normalised_s * 100)
        z = (math.log(o.normalised_s) - mu) / sd
        corr = corroborate(o, ratios[o.id], observations, ratios)
        w, cond = weight_for(o, z, corr)
        rk = (o.driver, o.segment_id, o.day_key, o.bucket)
        repeat_count[rk] = repeat_count.get(rk, 0) + 1
        w /= math.sqrt(repeat_count[rk])
        key = (o.segment_id, o.day_key, o.bucket, cond)
        cur = res.stats.get(key) or Stat(o.segment_id, o.day_key, o.bucket, cond)
        dkey = key + (o.driver,)
        new_driver = dkey not in seen_drivers
        seen_drivers.add(dkey)
        upd = cur.add(o.normalised_s, w, now_ms, new_driver)
        if cond == "EXCEPTIONAL":
            upd = replace(upd, outliers=upd.outliers + 1)
            res.quarantined += 1
        else:
            res.accepted += 1
        res.stats[key] = upd
        by_seg.setdefault(o.segment_id, [])
        by_seg[o.segment_id] = [s for s in by_seg[o.segment_id] if (s.segment_id, s.day_key, s.bucket, s.condition) != key] + [upd]
    return res
