# Learning Guide: GhostFix Java Files (For Python Developers)

This guide explains every Java file in Phase 1 in plain words, mapping each Java concept to the closest Python idea.

---

## Project Layout & Build (`pom.xml`, `mvnw`)

- **`pom.xml`** is Maven's equivalent of `pyproject.toml`: it declares project metadata, dependencies (`jackson-core`, `commons-compress`, `junit-jupiter`), and build plugins.
- **`mvnw` + `.mvn/wrapper/maven-wrapper.properties`** is the Maven Wrapper. Instead of installing Maven globally, running `./mvnw` downloads the exact pinned Maven version (`3.9.9`) into `~/.m2/wrapper/` and runs it with your installed JDK.
- **`<maven.compiler.release>21</maven.compiler.release>`** tells `javac` (from JDK 23) to target Java 21 language features and standard library APIs—like telling `mypy`/`ruff` to target Python 3.11 even when running Python 3.13.
- **Directory convention:** Java requires package names to match folders:
  - `src/main/java/com/ghostfix/...` → production code (like your Python package)
  - `src/test/java/com/ghostfix/...` → JUnit 5 tests (like `tests/`)
- **Running tests:** `./mvnw test` compiles everything and runs every JUnit 5 test class under `src/test/java` (like running `pytest`).

---

## Production Files (`src/main/java`)

### 1. `com/ghostfix/model/PositionPoint.java`
Represents one decoded row from a `readsb` `trace` array.

- **`public record PositionPoint(...)`**: A Java `record` is like Python's `@dataclass(frozen=True)`. Java automatically generates the constructor, immutable fields, getter methods (`point.lat()`, `point.nic()`), `equals`, `hashCode`, and `toString`.
- **Primitive vs. boxed types (`double` vs. `Double`, `int` vs. `Integer`)**:
  - Java primitives (`double`, `int`, `boolean`) **cannot** be `null`; if left unset they default to `0`, `0.0`, or `false`.
  - Boxed wrapper types (`Double`, `Integer`, `String`) **can** be `null` (just like Python's `float | None`, `int | None`, `str | None`).
  - We use boxed `Double` / `Integer` / `String` for optional fields (`lat`, `lon`, `altitude`, `groundSpeed`, `nic`, `nacP`, `source`) so missing values stay `null` and never silently turn into `0`.
- **Direct vs. carried-forward `nic`**: `PositionPoint.nic()` and `nacP()` store **only** the direct values from index 8 of that point. Carried-forward values are never written back onto `PositionPoint`.
- **Helper methods** (`hasCoordinates()`, `isAirborne()`, `isDirectAdsb()`, `isMlat()`): small pure methods on the record, just like methods on a Python dataclass. Note `"adsb_icao".equals(source)` puts the string literal first so it returns `false` safely when `source` is `null` (instead of throwing `NullPointerException`).

### 2. `com/ghostfix/model/AircraftTrack.java`
Represents one aircraft's full daily trace (`icao`, `baseTimestamp`, and chronologically ordered `points`).

- **Compact constructor (`public AircraftTrack { ... }`)**: Similar to Python's `__post_init__` on a dataclass, except it runs *before* the fields are assigned.
- **`Objects.requireNonNull(...)`** checks arguments eagerly (like `if points is None: raise TypeError`).
- **`List.copyOf(points)`** makes an unmodifiable shallow copy (like converting a Python `list` to a `tuple`) so callers cannot mutate a track's points after creation.

### 3. `com/ghostfix/model/Region.java`
A geographic latitude/longitude bounding box (`INDIA`, `BALTIC`, `UK`) with overloaded `contains(PositionPoint)` and `contains(double lat, double lon)` checks.

- **Method overloading**: Java allows two methods with the same name (`contains`) as long as their parameter types differ—unlike Python, where you use a single function with `isinstance(...)` checks.
- **`public static final`** constants are Java's module-level constants (like `REGIONS` in `scripts/analyze_regions.py`).

### 4. `com/ghostfix/ingest/TraceJsonParser.java`
Streams a single `readsb` trace file (either gzip-compressed or plain JSON) into an `AircraftTrack` using Jackson's low-level streaming parser.

- **`final class`**: Cannot be subclassed.
- **Jackson `JsonFactory` / `JsonParser` / `JsonToken`**: Unlike Python's `json.loads(...)` (which builds a full nested `dict`/`list` tree in memory first), Jackson's streaming parser walks tokens one by one (`START_OBJECT`, `FIELD_NAME`, `START_ARRAY`, `VALUE_NUMBER_FLOAT`, `VALUE_NULL`, `END_ARRAY`). Any fields we do not need are skipped directly on the stream with `parser.skipChildren()`.
- **`PushbackInputStream(..., 2)`**: Lets us read the first 2 bytes of the stream to check for the gzip magic header (`0x1f 0x8b`), then push those 2 bytes back so either `GZIPInputStream` or `JsonParser` sees the full stream from byte 0. This handles gzip-compressed members even when their filename ends in `.json`.
- **`try (JsonParser parser = ...)` (`try-with-resources`)**: Java's equivalent of Python's `with ... as parser:`. It automatically closes the parser when the block exits, even on an exception.
- **`Optional<AircraftTrack>`**: A container holding either a value or nothing (`Optional.empty()`), making "this file had no valid trace" explicit in the return type (like Python's `AircraftTrack | None`).
- **`throws IOException`**: Java distinguishes *checked exceptions* like `IOException`—methods that can fail on I/O declare `throws IOException` in their signature so callers must handle or propagate them.
- **Chronological sorting**: If any timestamp decreases compared to the previous point, `points.sort(Comparator.comparingDouble(PositionPoint::time))` sorts the list stably (TimSort, the same stable algorithm Python's `list.sort` uses). `PositionPoint::time` is a *method reference*, like `key=lambda p: p.time` in Python.
- **`private record RawPoint(...)`**: A tiny internal record inside `TraceJsonParser` used to hold raw offset points until the root JSON object finishes (so even if `"trace"` appears before `"timestamp"` in a JSON file, absolute times are still computed accurately).

### 5. `com/ghostfix/ingest/SplitTarTraceReader.java`
Streams one or more ordered split tar files (`.tar.aa`, `.tar.ab`) as a single continuous byte stream without extracting anything to disk and without loading a full day into memory.

- **`SequenceInputStream` + `LazyPathStreamEnumeration`**: Java's standard way to concatenate multiple `InputStream`s end-to-end—the Java counterpart of `MultiFileStream` in `scripts/analyze_regions.py`. `LazyPathStreamEnumeration` opens each file only when the previous one reaches EOF.
- **`BufferedInputStream(..., 1024 * 1024)`**: Adds a 1 MiB read buffer (like Python's `io.BufferedReader(..., buffer_size=1024*1024)`).
- **`TarArchiveInputStream`** (from Apache Commons Compress): Reads tar headers and entry payloads sequentially in stream mode (like `tarfile.open(..., mode="r|")`).
- **`NonClosingInputStream` (inner `FilterInputStream`)**: Because `GZIPInputStream` and `JsonParser` close their wrapped stream when finished, wrapping `TarArchiveInputStream` in a stream whose `close()` is a no-op ensures finishing one trace file never closes the outer tar archive.
- **`Consumer<AircraftTrack> trackConsumer`**: A functional interface representing a callback `void accept(AircraftTrack)`—just like passing a Python function `on_track(track)`. Each track is processed and immediately eligible for garbage collection, keeping memory flat.
- **Corrupt entry isolation**: If `TraceJsonParser.parse(...)` throws `IOException` on a corrupt gzip or broken JSON member, `SplitTarTraceReader` increments `traceFilesCorruptOrUnreadable` and moves cleanly to the next tar entry.

### 6. `com/ghostfix/ingest/RegionStatsCollector.java`
Consumes one `AircraftTrack` at a time via `accept(AircraftTrack)` and accumulates per-region counts in constant memory.

- **Separate direct vs. carried-forward counters**: `directNicPoints` and `nicWithin60sPoints` are distinct `long` counters. Carry-forward timestamps (`lastDirectNicTime`, `lastDirectNacPTime`) are updated only on direct ADS-B points, never on `mlat` or other sources.
- **`Double.NaN` as sentinel**: For internal per-track primitive `double` timestamps inside the hot loop, `Double.NaN` marks "not seen yet" (checked with `Double.isNaN(...)`), avoiding heap allocations for every single point.
- **`snapshot()`**: Copies the mutable internal counters into immutable `RegionCounts` records inside an unmodifiable `Map<String, RegionCounts>`.

### 7. `com/ghostfix/cli/RegionCrossCheckMain.java`
Command-line entry point (`public static void main(String[] args)`) that runs `SplitTarTraceReader` + `RegionStatsCollector` over the split tar archive, measures runtime and peak JVM heap usage via `ManagementFactory.getMemoryPoolMXBeans()`, and writes a JSON report using Jackson's streaming `JsonGenerator`.

- **`collector::accept`**: Method reference passed as the `Consumer<AircraftTrack>` callback—like passing `collector.accept` in Python.

### 8. `com/ghostfix/detect/DetectionCandidate.java`
An immutable `record` representing a single flagged point (`icao`, `time`, `lat`, `lon`, `detectorName`, `reason`). Named `DetectionCandidate` deliberately: detector outputs are **candidates** for review and evaluation, never confirmed spoofing.

### 9. `com/ghostfix/detect/Detector.java`
A Java `interface` defining the contract every detector implements (`name()` and `detect(AircraftTrack)`).

- Think of a Java `interface` as Python's `typing.Protocol` or `abc.ABC`: it declares method signatures with no fields, allowing different detectors to be plugged into the same evaluation pipeline later.

### 10. `com/ghostfix/detect/PositionJumpDetector.java`
Implementation of `Detector` that walks consecutive airborne direct ADS-B points in a track, computes great-circle distance with the haversine helper `distanceKm`, compares it against reported ground speed (defaulting to `600` knots when missing) multiplied by `1.5` plus a fixed position allowance (`1.0 km` by default), and returns candidate points. These margins are **initial guesses**, not calibrated parameters.

- **`implements Detector`** + **`@Override`**: Declares that this class fulfills the `Detector` interface; `@Override` asks the compiler to verify the method signature matches the interface exactly.
- **Overloaded constructors (`this(POSITION_ALLOWANCE_KM)`)**: The no-arg constructor uses the default `1.0 km` allowance, while `PositionJumpDetector(double positionAllowanceKm)` lets sensitivity sweeps run the exact same logic at `0.5`, `1.0`, `2.0`, and `5.0 km`.
- **Nested `public record JumpDetail(...)` + `detectDetailed(...)`**: Returns the exact same flagged jumps with structured fields (both positions, elapsed seconds, moved/allowed distance, ground speed, direct `nic`, and `stale` flag) for CSV sampling without changing the `Detector` interface. `detect(...)` calls `detectDetailed(...)` and maps each item to `DetectionCandidate`.
- **`new ArrayList<>()` & enhanced `for` loop**: Mutable list (like Python's `found = []`) and `for (PositionPoint current : track.points())` (like `for current in track.points:`).

### 11. `com/ghostfix/detect/PositionJumpSweep.java`
Single-pass streaming evaluator that feeds each `AircraftTrack` through `PositionJumpDetector` across multiple position allowances (`0.5, 1.0, 2.0, 5.0 km`) and regions (`Baltic, UK, India`) simultaneously.

- **Candidate region assignment**: Each candidate is assigned to a region by its own `(lat, lon)`, even if the previous point lay outside the region.
- **Fixed-seed reservoir sampling (`ReservoirSampler` using `java.util.Random`)**: Keeps a uniform random sample of up to `20` candidates per region in O(20) memory while streaming—similar to Python's `random.Random(seed)` with Algorithm R, without ever holding every candidate in RAM.
- **Sustained `nic = 0` overlap**: Tracks whether each flagged aircraft also had ≥3 consecutive direct airborne ADS-B `nic = 0` readings spanning ≥60 s after a `nic >= 7` reading.

### 12. `com/ghostfix/cli/PositionJumpMain.java`
Command-line entry point that streams the split tar archive once through `SplitTarTraceReader` into `PositionJumpSweep`, writes the full sensitivity JSON report (`results/position_jump_2026-12-27.json`), and writes the fixed-seed 20-candidate-per-region CSV (`results/position_jump_candidates_sample_2026-12-27.csv`) with a blank `my_verdict` column for manual inspection.

- **`Files.newBufferedWriter(...)`** inside `try (...)`: Java's counterpart of `with open(path, "w", encoding="utf-8") as f:`.
- **`String.format(Locale.ROOT, "%.2f", ...)`**: Formats floating-point timestamps and distances with `.` decimal points regardless of OS locale and avoids scientific notation (e.g. `1.798E9`). Missing `groundSpeed` or `nic` values are written as empty CSV fields, never `0`.

### 13. `com/ghostfix/detect/StopDAnalyzer.java`
Single-pass streaming analyzer for STOP D experiments (without modifying the default `PositionJumpDetector`): measures max-gap limits (`60, 300, 900 s`, no limit), higher-of-previous-and-current ground speed, and an independent count of direct airborne ADS-B points within `1 km` of `14.6316°N, 97.9064°E` at `>= 20,000 ft` and `< 60 kt`.

- **`public enum SpeedMode`**: Java `enum` (like Python's `enum.Enum`) listing the exact finite set of speed-resolution strategies.
- **`switch (mode) { case ... -> ...; }`**: A Java 21 switch expression that returns a value directly (with `yield` inside multi-line blocks), similar to Python's `match` statement but checked by the compiler for exhaustiveness.

### 14. `com/ghostfix/cli/StopDMain.java`
Command-line entry point that streams the split tar archive once through `StopDAnalyzer` and writes `results/stop_d_2026-12-27.json` using Jackson's streaming `JsonGenerator`.

---

## Test Files (`src/test/java`)

JUnit 5 is Java's equivalent of `pytest`: methods marked `@Test` are discovered and executed automatically, and assertions come from `org.junit.jupiter.api.Assertions.*` (`assertEquals`, `assertNull`, `assertTrue`, `assertThrows`, `assertDoesNotThrow`).

### 15. `com/ghostfix/ingest/TraceJsonParserTest.java`
Hand-written unit tests for `TraceJsonParser` covering gzip-compressed JSON, corrupt gzip (`assertThrows(IOException.class, ...)`), missing fields staying `null` rather than `0`, `null` index-8 aircraft objects, `"ground"` altitude leaving numeric altitude `null`, and out-of-order timestamps being sorted stably (including when `"trace"` appears before `"timestamp"`).

### 16. `com/ghostfix/ingest/SplitTarTraceReaderTest.java`
Builds a small multi-entry tar archive in memory using `TarArchiveOutputStream`, cuts its raw bytes right through the middle of a gzipped trace entry into two files (`fixture.tar.aa` and `fixture.tar.ab` inside a JUnit `@TempDir`, like pytest's `tmp_path`), and verifies that `SplitTarTraceReader` seamlessly streams the boundary-spanning record, skips non-trace files, and survives a corrupt gzip member.

### 17. `com/ghostfix/ingest/RegionStatsCollectorTest.java`
Unit tests for per-point region filtering, ground/stale separation, direct vs. ≤60 s carried-forward `nic`, MLAT isolation, single degraded GPS quality (`nic >= 7 → nic = 0`), and sustained degraded GPS quality (≥3 consecutive `nic = 0` spanning ≥60 s).

### 18. `com/ghostfix/detect/PositionJumpDetectorTest.java`
Eleven unit tests for `PositionJumpDetector`, all run automatically by `./mvnw test`:
1. `normalFlightProducesNoCandidates`
2. `impossibleJumpProducesCandidate`
3. `longGapWithPlausibleDistanceProducesNoCandidates`
4. `duplicateTimestampsDoNotThrowOrFlag`
5. `missingGroundSpeedDoesNotThrow`
6. `jumpBackToTrueTrackProducesCandidates`
7. `smallPositionNoiseAtVeryShortIntervalProducesNoCandidates`
8. `farAwayMlatPointBetweenNormalAdsbPointsProducesNoCandidate`
9. `groundPointAndNullCoordinatesAreSkippedWithoutThrowing`
10. `missingGroundSpeedWithImpossibleJumpIsStillFlagged`
11. `duplicateTimestampsWithDifferentPositionsDoNotThrowOrDivideByZero`

### 19. `com/ghostfix/detect/PositionJumpSweepTest.java`
Unit test verifying that `PositionJumpSweep` assigns candidates by their own position (including jumps from outside a region into a region), produces monotonic sensitivity counts across `0.5, 1.0, 2.0, 5.0 km`, tracks sustained `nic = 0` overlap, and writes the CSV sample with empty cells for missing `ground_speed`/`nic` and a blank `my_verdict` column.

### 20. `com/ghostfix/detect/StopDAnalyzerTest.java`
Unit tests verifying that `StopDAnalyzer` handles long-gap landing-speed cases across max-gap limits and higher-of-previous/current speed, and accurately counts `14.6316°N, 97.9064°E` cluster points, last-seen direct `nic`, and default `1 km` detector overlap.
