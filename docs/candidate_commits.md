# Candidate benchmark commits (static analysis only)

Generated 2026-11-22 from git history of the `eval-repos/` submodules. **Nothing here has been built or run through triage.** Each candidate: a fix-like commit changing 1-2 production `.java` files (<=80 changed lines) and 1-2 test `.java` files, with no other files touched. JSqlParser's `jsqlparser-index-kind` is already registered and verified.

Tiers: **A** = bug is a value-domain/representation confusion a qualifier hierarchy could plausibly express; **B** = plausible but weaker; **C** = logic/nullness/state bug, low expected type-system fit (useful as negative controls).

Before registering any entry: (1) confirm the test patch compiles on C-1 (tests may use symbols new in C), (2) run triage (`--stop-after triage`), (3) check the build on JDK 21 (see notes).

A second sweep on 2026-12-12 added 36 further candidates (33 with an in-commit regression test, 3 CMSX fixes needing a generated test) plus 10 verified alternates blocked by repo-level issues. See "Second sweep (2026-12-12)" at the end of this document. As before, nothing in that section has been built or run through triage; every row was verified statically (single parent, production/test split, regression method present at C) against the local clones.


## RoaringBitmap

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| A | `c7bd6849f58418b69b8f47ea5667a252b3758a01` | `2863e96d6715113dd32b9f2582bf962fdb57bbe6` | 2026-07-08 | fix: ReverseIntIteratorFlyweight short overflow (>32768 containers) (#836) | ReverseIntIteratorFlyweight.java, BufferReverseIntIteratorFlyweight.java | org/roaringbitmap/ReverseIntIteratorFlyweightManyContainersTest.java | reverseIterationYieldsEveryValueWithMoreThanShortMaxContainers | index stored as short overflows past 32768 containers: signed/unsigned (or container-index vs raw short) confusion |
| A | `2242bc0e92386fb5630d7edd22f350ac7be268b9` | `eaa61caff211f10becbcb487b4e92284c68f1da2` | 2026-10-19 | Fix nextAbsentValue and previousAbsentValue for keys from 32768 on (#881) | RoaringBitmap.java, ImmutableRoaringBitmap.java | org/roaringbitmap/TestRoaringBitmap.java, org/roaringbitmap/buffer/TestRoaringBitmap.java | absentValuesWithKeysFromTwoToThe31, previousAbsentValueOfZeroWithTheLargestValuePresent, absentValuesWithKeysFromTwoToThe31 | container key (unsigned 16-bit) compared as shifted signed int; key-vs-value domain confusion |
| A | `0b422495a18f1c003d50bd9f2aff705436d137b8` | `f66432403848d24bb14b527c99cf7b9f939e582c` | 2026-11-04 | Fix run container forEach at the ends of the unsigned value range (#902) | RunContainer.java, MappeableRunContainer.java | org/roaringbitmap/TestForEach.java, org/roaringbitmap/buffer/TestForEach.java | testRunAtIntegerMinValue, testRunAtIntegerMaxValue, assertForEachMatchesToArray | unsigned-range loop  wraps at the ends of the int range; value vs. offset/length |
| B | `51fa3d6d2ca2e7b250b11e73f5c7c502b2e68069` | `baea79f84f78a8b697b10af5e3e0de034d6c66e8` | 2026-10-19 | Fix limit() overflow when maxcardinality is near Integer.MAX_VALUE (#861) | RoaringBitmap.java, ImmutableRoaringBitmap.java | org/roaringbitmap/TestRoaringBitmap.java, org/roaringbitmap/buffer/TestRoaringBitmap.java | limitNearIntegerMaxValueDoesNotOverflow, limitNearIntegerMaxValueDoesNotOverflow | limit() overflow near Integer.MAX_VALUE; cardinality vs. int |
| B | `baea79f84f78a8b697b10af5e3e0de034d6c66e8` | `ffa685e6dbfb002c484f2bb5e0f3c5d6f5120088` | 2026-10-19 | Fix contains(long, long) for ranges ending in an absent key or at the end (#863) | RoaringBitmap.java, ImmutableRoaringBitmap.java | org/roaringbitmap/TestRoaringBitmap.java, org/roaringbitmap/buffer/TestImmutableRoaringBitmap.java | testContainsRange_LastKeyAbsent, testContainsRange_EndOfUniverse, testContainsRange_AgreesWithRangeCardinality | contains(long,long) range end / absent key; range-bound confusion |

## agrona

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| A | `2af8867dd59a0313ccd810f176e583c0a925eb5d` | `388e328c3f3bbe2b8dafa4c516d07aaf99b2b921` | 2025-12-18 | Fixes 2 bugs in the BufferUtil boundCheck. (#347) | BufferUtil.java | org/agrona/BufferUtilTest.java | shouldBoundsCheckByteArrayIndexWithoutLongOverflow, shouldBoundsCheckByteBufferIndexWithoutLongOverflow | bounds check: index + length overflow; index/length/capacity qualifiers (Index Checker-style) |
| A | `6ea35db9479a30d6b36d4544d2ca7e51ccb00f45` | `21abef9397e0eb981b319d1b60f373a7d9c10923` | 2026-11-20 | [Java] Fix DirectBufferDataInput readLine for unsigned bytes (#406) | DirectBufferDataInput.java | org/agrona/io/DirectBufferDataInputTest.java | shouldReadLinesIntoAppendableAlternativeCharset | signed byte read where unsigned required; signedness |
| B | `dba3c7ab09d2cfc2dbecde8bcfff601654a86276` | `e9124835f06286a83181b4b998b9c88b89590a38` | 2025-05-07 | [Java] Handle `nextOffset` overflow when inserting at the end of the buffer. | DistinctErrorLog.java | org/agrona/concurrent/errors/DistinctErrorLogTest.java | shouldWriteErrorAtEndOfTheBufferWithMaxIntCapacity | offset overflow when computing remaining capacity; offset vs. remaining |
| A | `8758c757db5df5475f78975050d7dcf2e6c4a441` | `ddbb495e1bb55b764798dac2b37acfce28aeeccd` | 2026-11-12 | [Java] Fix readUTF to support strings longer than 32767 bytes (#397) | DirectBufferDataInput.java | org/agrona/io/DirectBufferDataInputTest.java (abstract; run via DirectBufferDataInputAgronaTest) | shouldReadUtfLongerThan31Kilobytes | readUTF length limit (signed short vs unsigned length); promoted from B, see "Expected fit" |

## caffeine

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| A | `45fdb397dab51226fedbde9a916ac6bdeaa7df10` | `07156f73db8d30736afbe803078faf565c9f0c56` | 2026-03-29 | Fix ageOf to mask writeTime tag bit during refresh | BoundedLocalCache.java | com/github/benmanes/caffeine/cache/BoundedLocalCacheTest.java | ageOf_masksWriteTimeTagBit | writeTime has a tag bit that must be masked before subtracting: tagged vs raw nanos |
| A | `211dd547b743bcfc81cde2f9391441b6c22b806e` | `3c5dfc952f299009b32d3b83c2eb7d8b85892e1c` | 2026-02-21 | fix putIfAbsent calculating the read expiry from the offered new value | BoundedLocalCache.java | com/github/benmanes/caffeine/cache/BoundedLocalCacheTest.java | (inspect) | read-expiry computed from the offered new value instead of the existing value: oldValue/newValue confusion |
| B | `5993fc2ee7a1ce2b9a183f358ddeca4070f3e78e` | `fc44ba1dde66238effbc1bb784ae6e8a2520675a` | 2026-07-04 | Fix equals-receiver reversal in asMap read views | LocalAsyncCache.java, UnboundedLocalCache.java | com/github/benmanes/caffeine/cache/AsMapTest.java | containsValue_brokenCachedEquality, valuesRemove_brokenCachedEquality, entrySetContains_brokenCachedEquality | equals receiver reversed (cached value vs. caller-supplied); argument-order confusion |
| B | `07156f73db8d30736afbe803078faf565c9f0c56` | `b97bd0dd68f676f9fec589cc27fb90818878efe2` | 2026-03-29 | Fix SerializationProxy dropping zero-duration expiration on round-trip | SerializationProxy.java | com/github/benmanes/caffeine/cache/CacheTest.java | serialize_zeroDurationExpiration | zero-duration expiration dropped on serialization; duration units/sentinel |

## reactor-core

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| B | `c1d508641751d8439f49d6bcbbb555ca0abea195` | `a794eae1d1aacc684133e5124883e922467b8aab` | 2026-06-22 | Fix windowTimeout fair-backpressure index wraparound | FluxWindowTimeout.java | reactor/core/publisher/FluxWindowTimeoutTest.java | windowTimeoutFairBackpressure_unsentWindowDeliveredAfterIndexWrap | wrapped window index compared with > instead of !=; counter wraparound |
| B | `cd881ce4a27c401d7d3eb2d84c473334d509daa0` | `d358fb12380768da26928e752180a5868debb9db` | 2025-07-01 | Fix RetryBackoffSpec multiplier handling of fractional values (#4048) | RetryBackoffSpec.java | reactor/util/retry/RetryBackoffSpecTest.java | companionDelaysRetriesWithDefaultMultiplier, companionDelaysRetriesWithFractionalMultiplier | backoff multiplier truncated via (long) cast; Duration/nanos unit handling |
| C | `8573237b15693be90e2ff878cad3ed41a2f57958` | `98a2c9d0ab94a83e54d470266900e0b529b79f2f` | 2022-11-23 | Fix regression: Sinks.one()#tryEmitValue(null) (#3287) | SinkOneMulticast.java | reactor/core/publisher/SinkOneMulticastTest.java | nullTryEmitNextIsTurnedToTryEmitComplete | null passed to tryEmitValue treated as completion; nullness |

## jobrunr

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| B | `61c48de80b5d51dc4b4bd6b88e46760c850b7306` | `9a20480ece6120f7118e71fd47da8cdca080eace` | 2025-07-08 | Fix schedule durationBetweenSchedules validation that sometimes fails | Schedule.java | org/jobrunr/scheduling/ScheduleTest.java | durationBetweenSchedulesWithIntervals, durationBetweenSchedulesWithCronExpressions | schedule validation: next() must be computed from currentInstant; instant vs duration |
| C | `2033fa687c3726aedd4256e0cbedf4f9ab50970f` | `5907de3b58711616bc7f796e361088157f97e400` | 2026-10-26 | fix(core): reject combining scheduleAt and scheduleIn on JobBuilder | JobBuilder.java | org/jobrunr/scheduling/JobBuilderTest.java | testThatOnlyOneOfScheduleAtOrScheduleInIsAllowed | scheduleAt vs scheduleIn mutually exclusive; builder state |
| C | `498aaff72c345df4198bbd86e6648f0db76e0761` | `eb25c30c264aed1f5582c7e3a391d70fabd79b08` | 2026-06-24 | Fix Cron expression parsing during DST overlap (#1577) | CronExpression.java | org/jobrunr/jobs/RecurringJobTest.java, org/jobrunr/scheduling/cron/CronExpressionTest.java | testToScheduledJobsForDST, testCronDuringDst, now | cron parsing across DST overlap; local time vs instant (28 changed lines) |

## wiremock

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| B | `d774636cd490e0f81ae7ada01414d8ddf0b20eda` | `12d552a6f7f0ba8744e62c00f81980a17bf4d8d0` | 2026-10-27 | fix: replace a stub's old version in its scenario | Scenario.java | src/test/java/com/github/tomakehurst/wiremock/stubbing/ScenariosTest.java | replacesTheOldVersionOfAStubUpdatedWithinTheSameScenario | scenario update keeps the stub's old version: stale-vs-new mapping |
| C | `12d552a6f7f0ba8744e62c00f81980a17bf4d8d0` | `44957fe945a8a4eb2bd24e91738892be573833e6` | 2026-10-27 | fix: keep stub order when removing from a scenario | Scenario.java | src/test/java/com/github/tomakehurst/wiremock/stubbing/ScenariosTest.java | keepsTheOrderOfTheRemainingStubsWhenAStubIsRemoved | stub order lost when removing from a scenario |
| C | `c434a85f0bff99dfa0d68a5eb47c25b1f4d22ea6` | `074f265b58788d6abb28ac99b0168b0cb6557724` | 2026-11-17 | Fix NPE in Parameter one() method | Parameters.java | src/test/java/com/github/tomakehurst/wiremock/extension/ParametersTest.java, src/test/java/org/wiremock/webhooks/WebhookDefinitionTest.java | oneAcceptsANullValue, deserialisesExtraParametersWithNullValues | NPE in Parameters.one(): nullness |
| C | `e08dd98d90d48a13e549de39b9e626785f17d819` | `c03d6fcc99cd63e1cb22580fb955919dee48f3a1` | 2026-09-28 | Fix order-dependent multipart name and filename matching (#3514) | MultipartValuePatternBuilder.java | src/test/java/com/github/tomakehurst/wiremock/MultipartBodyMatchingAcceptanceTest.java | matchesMultipartNameAndFileNameIndependently | multipart name/filename matched order-dependently; name vs filename confusion |

## resilience4j

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| B | `cec580d01b3fc33dcb501043463f18ca881b9779` | `158b64c235ecec44791923e4155d7e74e1217c30` | 2026-09-23 | Fix ThreadPoolBulkheadConfig.from() mutating base config (#2507) | ThreadPoolBulkheadConfig.java | io/github/resilience4j/bulkhead/ThreadPoolBulkheadConfigTest.java | fromShouldNotMutateBaseConfig, fromShouldCopyAllFields | from() mutated the base config instead of a copy; shared mutable state |
| C | `21b45b2625d84e30fea79fd40f49c416cb899f68` | `4104cd2566ec7066b9b114ee5c8f4446a999dd35` | 2025-09-29 | [GH-2334] fix: reject TIME_BASED + LOCK_FREE when slidingWindowSize < 2 (#2358) | CircuitBreakerConfig.java | io/github/resilience4j/common/circuitbreaker/configuration/CircuitBreakerConfigurationPropertiesTest.java | shouldRejectLockFreeTimeBasedWithSize1 | config validation (TIME_BASED + LOCK_FREE size<2); precondition |
| C | `bdae34ae66a4f2d5d548b8e1c03d52358ce05f34` | `7333ba1a28cd53869f115a45ee669b76442df9bb` | 2026-08-31 | fix(ratelimiter): prevent SemaphoreBasedRateLimiter refresh task from terminating after a downw | SemaphoreBasedRateLimiter.java | io/github/resilience4j/ratelimiter/internal/SemaphoreBasedRateLimiterRefreshLimitRegressionTest.java | refreshSchedulerMustSurviveLimitDecreaseBelowAvailablePermits, refreshLimitClampsExcessPermitsWithoutThrowing | rate limiter refresh: permits clamp when limit decreases |

## picocli

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| B | `d567eff4d36bf08d456949187e02b24cbc5d3925` | `2158dcb92c89fe3d3e6ec28b22f6da5640ed3448` | 2022-02-28 | 1615: Fix bug in getCJKAdjustedLength() that double counts supplementary code points | CommandLine.java | src/test/java/picocli/CJKLengthTest.java | testCJKLengths, testLength | CJK length counted code units twice for supplementary code points: char vs code point; big single file |
| C | `b910763d03f5c7e268124109fec967ca98e2d59b` | `05ec0e83f77c945b9654d7824def8208e95211a5` | 2022-10-07 | Fix and unit test for issue 1834. | CommandLine.java | src/test/java/picocli/HelpTest.java | testIssue1834SynopsisForCharArrayOption | synopsis for char[] option |
| C | `bcb9cece79eb094276eadfa6e46f2f2a5f4bb576` | `94bc75d7a2c25fac7f7531a091427a102ff2bbd9` | 2022-10-07 | Fix and unit test for issue 1836. | CommandLine.java | src/test/java/picocli/MixinTest.java | testIssue1836CommandAliasOnMixin | command alias on mixin |

## JsonPath

| Tier | Commit (C) | Parent (C-1) | Date | Subject | Prod files | Test file | Test methods | Type-fit note |
|---|---|---|---|---|---|---|---|---|
| C | `5340aff05b9abd7e02de8db086b4a605310e7d70` | `66c54c36ab23a722bf41b600b21f70add14120ce` | 2022-05-10 | fix issue json-path#762 and add some test cases. (#821) | JsonSmartJsonProvider.java | com/jayway/jsonpath/Issue_762.java | testParseJsonValue | parse value in JsonSmartJsonProvider (2022, inactive repo) |
| C | `66c54c36ab23a722bf41b600b21f70add14120ce` | `678be51709da6542fe97ca44ab71c02435695133` | 2022-05-10 | [#789] Removed `unwrap()` method call from `getMapValue()` method of `JacksonJsonNodeJsonProvid | JacksonJsonNodeJsonProvider.java | com/jayway/jsonpath/JacksonJsonNodeJsonProviderMapperSupportTest.java | mapMethod_withJacksonJsonNodeJsonProvider_shouldUsingJsonNodeForMappingValues, readMethod_withJacksonJsonNodeJsonProvider_shouldReturnJsonNode, setMethod_withJacksonJsonNodeJsonProvider_shouldAcceptJsonNode | unwrap() wrongly applied in getMapValue (2022) |

## Per-repo notes (unverified; from build files / history, nothing was built)

- **RoaringBitmap**: multi-module (core `RoaringBitmap/`, `bsi`, `roaringbitmap` buffer variants); fixes often change the parallel `Mutable*` / `Immutable*` classes together, so one bug appears twice in the diff. Java 8 target; likely needs `source/target_compatibility: "8"` override and a JDK >= 17 toolchain check. Fast tests. **Recommended second target.**
- **agrona**: single Gradle project, Java 17, JUnit 5 + 4 mix, fast tests. Many fixes are overflow/bounds bugs on `DirectBuffer` code, the Index Checker / signedness family of properties.
- **caffeine**: heavy build (toolchains, Error Prone/NullAway plugins, TestNG + JUnit, many source sets). Tests under `caffeine/src/test` may be driven by TestNG test classes with data providers, so check that `--tests Class.method` selects them. Already compiled under NullAway, so nullness bugs are mostly pre-eliminated; the tagged-time and equals-order bugs are the interesting ones.
- **reactor-core**: very large module, Java 8 multi-release layout, slow compile/test. Concurrency bugs dominate; only the index-wrap and duration cases look tractable.
- **jobrunr**: Gradle multi-module; `core` tests are plain JUnit 5, but other modules use Testcontainers (Docker), so keep to `core`.
- **wiremock**: `buildSrc` + version catalog, tests start local HTTP servers (ports, slower, occasionally flaky). Good realistic code, weaker type-fit.
- **resilience4j**: multi-module Gradle with Groovy/Spock in some modules (not JUnit Java); candidates here are all in plain-Java modules. Fixes are small and well tested, weak type-fit.
- **picocli**: 20k-line `CommandLine.java` with Java 5/6 source level in the build. JDK 21 `javac` rejects `-source 5/6`, so a compatibility override is probably needed, and Checker Framework on a single 20k-line file will be slow. Treat as low priority.
- **JsonPath**: no fix commits since 2022 that meet the filter; stale repo. Low priority.

## Expected fit (recorded 2026-11-22, before any synthesis run)

The tier labels above were assigned from commit subjects alone. After reading each registered fix diff, every registered benchmark was given an `expected_fit` label in `benchmarks.yaml` (`good` / `builtin_only` / `poor`). The labels are a prediction to compare against pipeline outcomes later. The manifest loader ignores the field, and it is never shown to any agent.

How `SubtypingChecker` behaves decides most of these labels:
- It checks only pseudo-assignments: assignments, arguments, returns and overrides. It never checks comparisons or loop conditions.
- The result of arithmetic or bitwise operators takes the LUB of the operands' qualifiers, so `x & ~1L` cannot drop a qualifier.
- An unannotated cast keeps its operand's qualifier, so narrowing casts are invisible.
- Flow refinement applies to locals only, never to conditionals.

Two more constraints matter:
- Under the repair-stage declaration lock (`DiffAwareAstGuard` guard 4), changing a field's type is `SIGNATURE_TAMPERING`.
- Checker selection is an explicit agent decision recorded in `synthesis_decision.json`; a built-in checker is selected deliberately, not as a fallback when no qualifier sources are written. The selected decision must satisfy `synthesis.allowed_checkers`, and the built-in processor is configurable through `synthesis.builtin_checker`.

| Benchmark | Expected fit | Rationale |
|---|---|---|
| `caffeine-putifabsent-read-expiry` | good | Confusion between two values of the same type: `value` is passed where `oldValue` belongs. With `@Present` as the default and the offered value `@Offered` (a supertype), `expireAfterRead(prior, key, value, ...)` is ill-typed. `oldValue = prior.getValue()` refines to `@Present`. That line is the only caller, and generated `Node` classes need no annotations. |
| `agrona-readline-unsigned` | good | `readByte()` returns `@SignExtended`, a supertype of the default. The local `nextByte` refines to it, and `appendable.append((char) nextByte)` fails because JDK parameters take the default. The natural fix, `readUnsignedByte()`, is the upstream fix. |
| `agrona-readutf-unsigned-length` | good | Same shape as readline. `readShort()` returns `@SignExtended`, and `size` flows into project-code sinks (`boundsCheck0`, `getStringWithoutLengthUtf8`). The natural fix, `readUnsignedShort()`, is the upstream fix. Changing a local's type is permitted. |
| `roaringbitmap-absent-values` | builtin_only | The bug is the comparison `fromValue < containerKey << 16`, which `SubtypingChecker` never checks. The Signedness Checker flags `<` on unsigned operands, and its natural fix (`Integer.compareUnsigned`) is behaviourally correct. |
| `roaringbitmap-runcontainer-foreach` | poor | Overflow in a loop condition. The Signedness Checker would flag `l - le <= base`, but the obvious `compareUnsigned` repair is wrong: with key 0, run start 5 and length 10, it skips the run. Only the upstream rewrite (iterate `0..le`) is correct. |
| `roaringbitmap-reverse-iter-short` | poor | Truncation by `(short)`, which a marker lattice cannot see. The Value Checker (`@IntRange`, Level 2) could flag it, but the only fix changes the field `short pos` to `int`, which the declaration lock rejects. |
| `caffeine-agetof-tagbit` | poor | Tagged versus untagged nanos is a natural qualifier, and `TimeUnit.convert` would be a default-qualified sink. But untagging via `& ~1L` keeps `@Tagged` under LUB propagation. A fix needs a helper (banned at Level 0), a custom refinement rule (executable checker code), or a qualified cast, which is effectively a suppression. 13 other `getWriteTime()` uses would add noise. |
| `agrona-bounds-check` | poor | Overflow in `index + length` plus a missing negative-length check, with no confusion between kinds of values. The Index Checker does not reason about overflow, and `@NonNegative length` shifts the obligation to callers rather than producing the upstream runtime check. |

`synthetic-id-swap`, `cmsx-assignment-extension` and `jsqlparser-index-kind` predate this review and are unlabelled.

Added by hand after the review: `cmsx-authorized-user-admin-check` (`41c074e6`, parent `3ac20f9c`, 2025-04-15, "Fix Principal"). The commit changed `Principal.isCMSXAdmin`/`isSubAdmin` from `authorizedUser(em)` to `authenticatedUser(em)` and shipped no test, so the benchmark supplies a new `cms.auth.PrincipalAdminCheckTest` through `test_patch`. No `expected_fit` label is recorded: this is a behavioural security regression, and whether a synthesized lattice can express the authenticated-vs-authorized distinction depends on the synthesis run. The regression test is behavioural (admin viewing as a student keeps CMSX admin rights), not checker-driven.

Also added by hand: `cmsx-cli-token-authenticated-user` (`3098c5d3`, parent `909f9dc3`, 2026-05-11, "Address privilege escalation issue."). This is the same authenticated-vs-authorized confusion in the CLI bootstrap path: `GenerateTokenForCLI` minted a Bearer token for `authorizedUser(em)` instead of `authenticatedUser(em)`, letting an administrator who was viewing as a student obtain a CLI token for that student. The commit updates `GenerateTokenForCLITest` itself, so the manifest derives the test patch from the commit and needs no hand-written `test_patch`.

Also added by hand: `cmsx-3e06102a` (`3e06102a`, parent `5420ef09`, 2025-10-15, "Fix iCal download date and description bugs, take 2 (#2972)"). `ICSFactoryImpl` created each all-day event from `dueDate - MILLIS_PER_DAY` instead of the assignment's local due date in a canonical ET zone, and formatted descriptions with week-based `YYYY` plus only an `EDT` → `ET` replacement. The commit adds `test/cms/controller/ics/ICSFactoryTest.java` itself, so the manifest derives the test patch from the commit and needs no hand-written `test_patch`. `ICSFactoryTest#buildAssignmentsICS_createsCorrectAllDayEvent` was checked manually: it fails on parent `5420ef09` (expected `20230715` but was `20230714`) and passes on `3e06102a`. No `expected_fit` label is recorded: this is a date/time and formatting regression, not checker-driven.

Also added by hand: `cmsx-31291407` (`31291407f443a67624e673b10b37a6cbc424b2ff`, short `31291407f`, parent `fe833c9dd4ecc06626ce57c2db0046ffaddc0453` / `fe833c9d`, 2026-02-03, "Numerical fields and scientific notation (#3098)"). `StringUtil.parseFloat` scanned the input for any letter and rejected valid scientific-notation values such as `1e2`, which blocked numeric assignment score fields; the fix delegates to `Float.parseFloat` while rejecting non-finite results. The commit adds `test/cms/www/util/StringUtilTest.java` itself, so the manifest derives the test patch from the commit and needs no hand-written `test_patch`. `StringUtilTest#parseFloatTest` was checked manually: it fails on parent `fe833c9d` (NumberFormatException on `1e2`) and passes on `31291407f`. No `expected_fit` label is recorded: this is a numeric parsing regression, not checker-driven.

Rejected promotion: caffeine `5993fc2e` (equals-receiver reversal). Flagging `cachedValue.equals(value)` needs a receiver qualifier on the JDK's `Object.equals`, which requires `.astub` overlays (not in MVP).

## Disabled for now: caffeine (2026-11-23)

Both caffeine benchmarks (`caffeine-agetof-tagbit`, `caffeine-putifabsent-read-expiry`) and the `caffeine` crawler target in `repos.yaml` are commented out. Uncomment them to re-enable. The build integration works: Phase 0's probes passed checks P3-P5 at `07156f73`, and the checker runs on caffeine's JDK 25 toolchain. The problem is the test suite.

- **The full suite cannot finish within the build timeout.** Application and verification both run the project's full `test` task, and every Gradle invocation has a 900 s timeout (`agent.timeout_ms`). Caffeine's `test` task runs the whole `@CacheSpec`-parameterized suite: 19 test files use `@CacheSpec`, and `AsMapTest` alone has 295. Each test runs across many cache configurations, and caffeine's own CI shards this suite across jobs. A run would hit the timeout in application, retry, and fail without a verdict. Preflight would report `suite_timeout` after spending the full 15 minutes finding out.
- **The JDK it needs comes from host state.** At the benchmark commits caffeine compiles and runs on JDK 25. That JDK is on this machine only because Gradle auto-downloaded Zulu 25 into `~/.gradle/jdks`. Preflight disables auto-download, and the Docker runtime image (Phase 1) would need JDK 25 added.
- **Not measured yet.** The suite's actual duration was never measured. The one preflight attempt on `caffeine-putifabsent-read-expiry` ended in a transient error, not a result. The timeout expectation comes from the build configuration and caffeine's CI.

What would bring it back:
- narrowing what the pipeline runs, either test selection or a benchmark-level setting that uses caffeine's own scope properties (`implementation`, `compute`, `keys`, `values`, `stats`, `shardCount`, `shardIndex` on the `test` task);
- or a longer timeout for this benchmark;
- plus JDK 25 in the runtime image.

Leaving caffeine out removes `caffeine-putifabsent-read-expiry`, one of the three benchmarks with `expected_fit: good`.

## Second sweep (2026-12-12)

Source: git history of the `eval-repos/` repositories (RoaringBitmap, agrona, JSqlParser, resilience4j, picocli, cmsx checked out locally; reactor-core, jobrunr, wiremock and JsonPath are uninitialized submodules locally, so those rows were verified in blobless clones of the same upstreams — run `git submodule update --init` for them before registering). This sweep widened the earlier filter: a candidate may touch up to ~90 production lines, and three CMSX fixes with no test are included with a generated-test plan (the pipeline can supply the test through `test_patch`, as `cmsx-authorized-user-admin-check` already does).

Every row below was verified statically on 2026-12-12: the commit is non-merge with exactly the listed single parent, the production/test file split and changed-line counts are from `git show --numstat`, and the named regression method exists at C (and, except where marked "assertion-only", does not exist at the parent). Nothing has been built or run through triage. Before registering any entry: run `--stop-after triage` to confirm the test patch compiles on C-1, fails there, and passes on C; run preflight (parameterized-test selection by class+method is unverified for the rows that use it).

Tiers as before: **A** = value-domain/representation confusion a qualifier hierarchy could plausibly express; **B** = plausible but weaker; **C** = logic/nullness/state bug (negative-control flavour). "Proposed id" is the suggested `benchmarks.yaml` id; the build columns (subproject, Java level, branch) are the values the entry should carry, taken from the existing entries for that repository. No Maven-only project is listed: preflight rejects `pom.xml` builds, so new repositories would have to be Gradle-based, and the existing pools already exceed the target.

Registration status (2026-12-12, later the same day): the 33 candidates with in-commit tests below are now registered in `benchmarks.yaml` under their proposed ids (with subproject/Java-level/branch values as described per section) and a full-pipeline batch for exactly those 33 was launched with model `opencode/muse-ember-1.1-free` (see `benchmarks.batch33.yaml` / `project_config.batch33.yaml`, temporary batch files). That in-container batch aborted after ~29 minutes (JVM SIGBUS in libc under the container's 8 GiB / mounted-volume limits, exit 134) with only the first three entries started — their ingestion/triage/synthesis stages succeeded and are CAS-cached for reuse. The batch is to be relaunched on the host (same command and batch files) by the user; do not run both at once (shared `data/pipeline.db`). The three CMSX NO-TEST rows are **not** registered yet: they still need generated tests supplied through `test_patch` and triage verification before they can be added. Registering the agrona byte-order entry exposed a pre-existing pipeline bug — `TestPatchSupport` trimmed trailing whitespace when reassembling diff blocks, deleting a hunk's final blank context line and corrupting the derived test patch (`INVALID_TEST_PATCH`); fixed in `TestPatchSupport` (`trimPatchEnd`, newline-only trim) with a regression test in `SupportPatchAndEvidenceTest`.

### RoaringBitmap (subproject `roaringbitmap`, Java 8, branch `master`)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `roaringbitmap-limit-overflow` | `51fa3d6d2ca2e7b250b11e73f5c7c502b2e68069` | `baea79f84f78a8b697b10af5e3e0de034d6c66e8` | 2026-10-19 | Fix limit() overflow when maxcardinality is near Integer.MAX_VALUE (#861) | `RoaringBitmap.java`, `ImmutableRoaringBitmap.java` (28) | `org.roaringbitmap.TestRoaringBitmap#limitNearIntegerMaxValueDoesNotOverflow` | B | cardinality arithmetic overflows `int` near `Integer.MAX_VALUE` |
| `roaringbitmap-contains-range-end` | `baea79f84f78a8b697b10af5e3e0de034d6c66e8` | `ffa685e6dbfb002c484f2bb5e0f3c5d6f5120088` | 2026-10-19 | Fix contains(long, long) for ranges ending in an absent key or at the end (#863) | `RoaringBitmap.java`, `ImmutableRoaringBitmap.java` (30) | `org.roaringbitmap.TestRoaringBitmap#testContainsRange_LastKeyAbsent` (sibling `#testContainsRange_EndOfUniverse` also added) | B | exclusive range end vs last present/absent container key |
| `roaringbitmap-addoffset-mult65536` | `db7112deead76b92563dab4af5776e65f972e338` | `e0ede57176aa0dee72dc1cd5fc9a721c3f414f1e` | 2026-10-19 | Discard out-of-range containers in addOffset for multiples of 65536 (#868) | `RoaringBitmap.java`, `MutableRoaringBitmap.java` (6) | `org.roaringbitmap.TestRoaringBitmap#addOffsetMultipleOf65536DiscardsValuesOutOfRange` | A | container key + offset must stay in the unsigned 16-bit key domain; wrapped keys alias low containers |
| `roaringbitmap-ornot-rangeend` | `cdf71a3a2b965bedf04342f728eb066b7387342b` | `51fa3d6d2ca2e7b250b11e73f5c7c502b2e68069` | 2026-10-19 | Fix two orNot bugs: bits leaking past rangeEnd and dropped last key (#859) | `RoaringBitmap.java`, `ImmutableRoaringBitmap.java`, `MutableRoaringBitmap.java` (40) | `org.roaringbitmap.TestRoaringBitmapOrNot#orNotDoesNotLeakBitsOfOtherBeyondRangeEnd` | B | `rangeEnd` bound leaked bits past the end and dropped the last key at the bound. Note `baea79f8` → `51fa3d6d` → `cdf71a3a` are consecutive commits in one stack; each entry's parent already contains the previous fix |
| `roaringbitmap-flip-overflow` | `38d06e4955ea983fba6f46d30fb1b9cf5d9c02dc` | `8e1c0a0e6bdcc6e8fe53c98a2e40ae008d401e27` | 2025-06-13 | Fix overflow in ImmutableRoaringBitmap#flip (#774) | `buffer/ImmutableRoaringBitmap.java` (16) | `org.roaringbitmap.buffer.TestImmutableRoaringBitmap#testImmutableRoaringBitmapFlip_WithRangeEndInMaxHighBitsContainer` | A | unsigned 16-bit `char` key loop wraps past 0xFFFF; use the Immutable-variant test named here (the Mutable-named sibling test is not in this commit's production diff) |

### agrona (subproject `agrona`, Java 17, branch `master`)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `agrona-distincterrorlog-offset-overflow` | `dba3c7ab09d2cfc2dbecde8bcfff601654a86276` | `e9124835f06286a83181b4b998b9c88b89590a38` | 2025-05-07 | [Java] Handle `nextOffset` overflow when inserting at the end of the buffer | `DistinctErrorLog.java` (14) | `org.agrona.concurrent.errors.DistinctErrorLogTest#shouldWriteErrorAtEndOfTheBufferWithMaxIntCapacity` | B | `nextOffset` arithmetic overflows at buffer end; offset vs remaining capacity (re-verified from the first sweep) |
| `agrona-readstringutf8-byteorder` | `98ab680c81ba706d1be5e7e9c073a7e73d76b2e3` | `27ce24a603216b15034388c5f93664319a230e04` | 2026-11-17 | Fix byte order handling in DirectBufferDataInput.readStringUTF8() (#401) | `DirectBufferDataInput.java` (2) | `org.agrona.io.DirectBufferDataInputJDKTest#shouldReadUtf` | A | length prefix read in native/default order instead of the configured `ByteOrder`. The test patch also touches the abstract base and the Agrona subclass (3 test files) |
| `agrona-asciiencoding-nonascii-digits` | `59187fa4c9d76865755839e6e039cd3233ac532c` | `b177973d58954b75b8ffd1baf36704c4286122f1` | 2026-09-18 | [Java] Reject non-ASCII digit look-alikes in AsciiEncoding SWAR fast paths (#367) | `AsciiEncoding.java` (40) | `org.agrona.AsciiEncodingTest#shouldRejectNonAsciiCharsWhoseLowByteLooksLikeADigit` | A | non-ASCII char accepted as a digit after its high byte shifts out of the packed word; char vs byte domain. Assertion-only: the method pre-exists at the parent and the commit adds assertions to it |
| `agrona-readstringascii-position` | `bc601e9beb52413eec892f749564d5e4156c574f` | `8208fb38d746707a094f0dccd84401ae19e33e59` | 2026-10-10 | [Java] Advance DirectBufferDataInput position past the ASCII string length prefix (#382) | `DirectBufferDataInput.java` (4) | `org.agrona.io.DirectBufferDataInputAgronaTest#shouldAdvancePositionPastAsciiStringAndItsLength` | B | cursor advanced by the string length only, forgetting the length prefix; position vs length |

### JSqlParser (subproject `""`, Java 11, branch `master`)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `jsqlparser-partition-key-kind` | `42d4670e5c11e3a753ebd360fc87e5c07e6554e0` | `01926d1011db8c900423abddaa010adbcf5f3e5a` | 2026-09-25 | fix: replace partition key representations consistently (#2710) | `TablePartitioning.java` (24) | `net.sf.jsqlparser.statement.create.PartitionKeyMutationTest#replacingSingleKeyWithSeveralKeysChangesBothRenderers` | B | stale partition-key representation kept after switching kind; same shape as the registered `jsqlparser-index-kind` |
| `jsqlparser-cleared-keys-editable` | `166f0a27a82e3c57477a3408c523aa815aa92639` | `6c84b6b65daf8b2b71a737dcc2c8826df1881789` | 2026-10-13 | fix: keep cleared index and constraint keys editable (#2775) | `KeyColumnSource.java` (8) | `net.sf.jsqlparser.statement.create.KeyColumnSourceMutationTest#clearedNamesCanBeRepopulatedThroughBothAppendApisAndTheLiveList` | C | cleared keys became an immutable empty list instead of a live editable list. Risk: the method is a `@ParameterizedTest` — class+method selection is unverified |
| `jsqlparser-values-deparse-clauses` | `eae8eb190c88870826d2ddf2be0585b28927d1b9` | `e2757d6629c5746e1256e9abcd5553420e130199` | 2026-11-21 | fix: keep ORDER BY, LIMIT, OFFSET and FETCH when deparsing VALUES (#2943) | `SelectDeParser.java` (18) | `net.sf.jsqlparser.statement.values.ValuesTest#testOrderByLimitOffsetAndFetch` | C | ORDER BY/LIMIT/OFFSET/FETCH clauses dropped when deparsing a VALUES clause; omission rather than value confusion |

### resilience4j (Java 21, branch `master`; subproject varies per row — plain-Java modules only)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `resilience4j-bulkhead-from-mutation` | `cec580d01b3fc33dcb501043463f18ca881b9779` | `158b64c235ecec44791923e4155d7e74e1217c30` | 2026-09-23 | Fix ThreadPoolBulkheadConfig.from() mutating base config (#2507) | `resilience4j-bulkhead/…/ThreadPoolBulkheadConfig.java` (9) | `io.github.resilience4j.bulkhead.ThreadPoolBulkheadConfigTest#fromShouldNotMutateBaseConfig` | B | `from()` mutated the base config instead of copying it; base-vs-derived aliasing |
| `resilience4j-ratelimiter-refresh-survives` | `bdae34ae66a4f2d5d548b8e1c03d52358ce05f34` | `7333ba1a28cd53869f115a45ee669b76442df9bb` | 2026-08-31 | fix(ratelimiter): prevent SemaphoreBasedRateLimiter refresh task from terminating after a downward limit change (#2490) | `resilience4j-ratelimiter/…/SemaphoreBasedRateLimiter.java` (6) | `io.github.resilience4j.ratelimiter.internal.SemaphoreBasedRateLimiterRefreshLimitRegressionTest#refreshSchedulerMustSurviveLimitDecreaseBelowAvailablePermits` (sibling `#refreshLimitClampsExcessPermitsWithoutThrowing` also added) | A | permits vs limit: a negative `release(n)` when the limit drops below available permits killed the refresh task. Small timing-flake risk (condition waits) |
| `resilience4j-circuitbreaker-permit-leak` | `2f3d998c85f10b8ff88a3dca9f24bacf11c3a250` | `94982b82577d06e7e76ef5fe0e4a7329b8fb2ddd` | 2026-07-08 | Issue #2324: Prevent permit leak when a CircuitBreaker record/ignore predicate throws (#2488) | `resilience4j-circuitbreaker/…/CircuitBreakerStateMachine.java` (23) | `io.github.resilience4j.circuitbreaker.internal.CircuitBreakerThrowingPredicateLeakTest#shouldNotLeakPermitWhenRecordExceptionPredicateThrowsInHalfOpen` | B | permit acquired but never released on the predicate-throws path |
| `resilience4j-hedge-duration-supplier-copy` | `41544fc1b014ac49f5417ac53c5a51f027ff9a69` | `ec79f4a66d0890b3ea64b47ca6b48e7e1f98841d` | 2026-06-16 | Preserve durationSupplierType when copying HedgeConfig (#2457) (#2478) | `resilience4j-hedge/…/HedgeConfig.java` (1) | `io.github.resilience4j.hedge.HedgeConfigTest#shouldInitializeDurationSupplierTypeFromOtherConfig` | B | configured duration-supplier type lost on copy, reverting to the default |

### CMSX (subproject `""`, Java 21, branch `master`, `production_roots: ["src"]`, `test_roots: ["test", "regression/src"]`; heavy build as for the registered entries)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `cmsx-import-null-choice-id` | `d438e13d0f524f8ae87cc33ef680fcc64f1faa49` | `12aa3c45d219810d6a33019fd3873d9488a13659` | 2026-10-06 | Fix import for null choices | `Problem.java`, `TransactionHandler.java`, `AssignmentXMLBuilder.java` (27) | `cms.www.xml.CourseImportExportTest#importAssignment_multipleChoiceWithCorrectAnswer_keepsIt` (sibling `#importAssignment_multipleChoiceWithNoCorrectAnswer_succeeds` also added) | A | exported correct answer is a global choice DB id, but the import field expects the position index among newly created choices; ID-kind conflation. `TransactionHandler.java` is huge (slow checker) |
| `cmsx-addadmin-null-param` | `9664aa7eef03b0a19b5f47c659313011a6faa2b4` | `dc7218f4f8809f312687ddc6d55288cc4beed98c` | 2026-08-30 | Null-safe request parameter reads in admin/beta-tester actions | `AddAdminAction.java`, `AddBetaTestersAction.java` (21) | `cms.www.action.actions.AddAdminActionTest#execute_missingNetidParam_doesNotThrowAndDoesNotAddAdmin` | C | NPE from `.trim()` on a missing request parameter; absent vs present-empty |
| `cmsx-grading-unassigned-parts` | `60753cc62b8c4baf410a903fdc0356a9c3424265` | `68e84b6b8c43edbfb3dc8eaefb45c63debf68e4a` | 2026-02-20 | Restrict Grading Unassigned Parts of Problems (Backend) (#3000) | `Principal.java`, `TransactionHandler.java` (90 raw, ≈25 ignoring whitespace) | `cms.www.TransactionHandlerTest#addGradesComments_unassignedGrader_failsToSetGrade` | A/B | grader assignment was checked at assignment granularity instead of problem granularity; assignment-id vs problem-id. Risks: mostly-whitespace churn in `Principal.java`, the test patch also carries a 1-line `RubricItemRequestHandlerTest` hunk, and `TransactionHandler.java` is huge |
| `cmsx-stringutil-netid-list` | `ad7d29cf724bcc9f612348fab4a6219b6a923a67` | `715be927bfc874f79d1838dfe36a778fd48a913c` | 2025-03-25 | Add/Drop students typein is too particular (#2658) | `StringUtil.java` (4) | `cms.www.util.StringUtilTest#splitNetIDsFromListTest` | B | netid list parsed as comma-only, rejecting whitespace/quote-separated input. Risk: the parent predates CMSX's Java 21 toolchain upgrade (no toolchain block in the parent's `build.gradle`), so preflight must confirm the `"21"` entry settings build there; the test patch also touches `regression/src/tests/StudentListTest.java` |
| `cmsx-viewas-course-details` | `ce891d87da4a2400926c7b0a9e33c7aff1a6ec63` | `4e03a93f390d7e7b2067d3a2ca09e0c3e29710ea` | 2026-09-02 | Fix ViewAs logic | `GetCourseDetailsData.java` (5) | **NO-TEST — generate one**: drive the endpoint with a Principal whose authorized (View-As) user is a student in the course but whose authenticated user is staff; assert the returned course data is the student's | A | student branch picked `authenticatedUser` instead of `authorizedUser` — the inverse direction of the registered `cmsx-authorized-user-admin-check`. Needs EM/CoursePrincipal test fixtures |
| `cmsx-debugonly-test-apis` | `3627bc6e4117128c0dd03e69de34d04828947f46` | `3098c5d3d977c8bc7ec1fb28e8ad24d313e35a7d` | 2026-05-12 | Protect test apis | `ApiAction.java`, `DebugOnly.java` (new), `BasicTestSetup.java`, `BasicTestTearDown.java` (46, 4 files) | **NO-TEST — generate one**: build `ApiAction` for the `BasicTestSetup` endpoint with the parent builder (no debug flag settable) and `SystemProperties.debug=false`; assert rejection | A | debug/test endpoints were reachable in production; the fix moves the check to a per-method `@DebugOnly` annotation. Risks: 4 production files breach the usual guideline (two are 2-line annotation additions), test relies on static `SystemProperties.debug`, parent is the registered `cmsx-cli-token-authenticated-user` commit |
| `cmsx-groupxml-file-late-flag` | `089712518745576c307fcc60bb2ffd47b513c26b` | `19c7b83cf77b12a13a168f7d3fa1c72ab975c46d` | 2026-05-07 | File-level granularity for late assignment marking | `GroupXMLBuilder.java` (3) | **NO-TEST — generate one**: unit-test `GroupXMLBuilder.buildSubmissionsSubtree` with two `SubmittedFile`s, one late and one not; assert per-file `lateSubmission` attributes differ. The commit itself only tweaks a Selenium test and a JSP | A | a group-level late flag was stamped on every file instead of each file's own status; group vs file granularity. Needs EM-backed `Group`/`SubmittedFile` fixtures |

### picocli (subproject `""`, Java `"8"` override as in `repos.yaml`, branch `main`; every fix except `AutoComplete.java` is inside the ~20k-line `CommandLine.java`, so checker runs will be slow)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `picocli-bool-arity0-default-false` | `6aa90af41bce2420e0e6672e471e2fde5435972e` | `a99045eb54dadaacdba32eee9df810887de90eb5` | 2025-04-13 | [#2380] Bugfix: boolean with `arity=0` and `defaultValue=false` behaved unexpectedly | `CommandLine.java` (16) | `picocli.Issue2380#testIssue2380` | B | an explicit parse-time toggle was applied while initializing defaults; default-initialization vs explicit-input confusion |
| `picocli-cjk-codepoints` | `d567eff4d36bf08d456949187e02b24cbc5d3925` | `2158dcb92c89fe3d3e6ec28b22f6da5640ed3448` | 2022-02-28 | 1615: Fix bug in getCJKAdjustedLength() that double counts supplementary code points | `CommandLine.java` (33) | `picocli.CJKLengthTest#testCJKLengths` | B | UTF-16 code units counted where code points were meant (re-verified from the first sweep). Risk: the 2022 parent declares source level 1.5, so the entry's `"8"` compatibility override must carry the build |
| `picocli-autocomplete-quoted-space` | `8c471fef95baff43d05dc4e4813455ee349c2d9c` | `0207de4b440ee0aec21c7f9dcfe24bb5217c172a` | 2022-07-28 | Fixes #1754 | `AutoComplete.java` (16) | `picocli.AutoCompleteTest#basic` | A/B | a completion candidate containing a space was emitted as a single shell word instead of one quoted bash-array element; raw vs quoted token. Assertion-only modification of a pre-existing method; the test patch also carries 4 `.bash` resources under `src/test/resources`, which the path-based test-patch split classifies as test files. Same 2022 source-level caveat |
| `picocli-fallback-null-value-collection` | `2944addb8ba34d2ee6f97564bd43128bb62ec382` | `692efe836105528e683d7998a0d1741b46dfefb7` | 2023-04-07 | [#1993] Bugfix: fallbackValue=Option.NULL_VALUE did not work for Collection or array options | `CommandLine.java` (3) | `picocli.FallbackTest#testIssue1993List` | B | the `Option.NULL_VALUE` sentinel was conflated with an absent fallback for collection/array options |

### wiremock (subproject `""` as in `repos.yaml` — tests live in the root project, production in `wiremock-core` — Java 17, branch `master`; `repos.yaml` predicts `suite_timeout` for the full suite, so confirm during preflight that the root `checkerPass` task type-checks the `wiremock-core` sources)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `wiremock-scenario-replace-stub-version` | `d774636cd490e0f81ae7ada01414d8ddf0b20eda` | `12d552a6f7f0ba8744e62c00f81980a17bf4d8d0` | 2026-10-27 | fix: replace a stub's old version in its scenario | `Scenario.java` (3) | `com.github.tomakehurst.wiremock.stubbing.ScenariosTest#replacesTheOldVersionOfAStubUpdatedWithinTheSameScenario` | A | a scenario update kept the stub's old version; old-vs-new mapping. Server-free unit test |
| `wiremock-parameters-null-one` | `c434a85f0bff99dfa0d68a5eb47c25b1f4d22ea6` | `074f265b58788d6abb28ac99b0168b0cb6557724` | 2026-11-17 | Fix NPE in Parameter one() method | `Parameters.java` (3) | `com.github.tomakehurst.wiremock.extension.ParametersTest#oneAcceptsANullValue` | C | NPE because `Map.of` rejects null values; nullness negative control. Server-free unit test |
| `wiremock-multipart-name-filename` | `e08dd98d90d48a13e549de39b9e626785f17d819` | `c03d6fcc99cd63e1cb22580fb955919dee48f3a1` | 2026-09-28 | Fix order-dependent multipart name and filename matching (#3514) | `MultipartValuePatternBuilder.java` (12) | `com.github.tomakehurst.wiremock.MultipartBodyMatchingAcceptanceTest#matchesMultipartNameAndFileNameIndependently` | A | name and filename constraints overwrote each other depending on call order; name-vs-filename confusion. Acceptance test starts a local WireMock server (slower, occasionally flaky) |

### jobrunr (subproject `core`, Java 8, branch `master`, `runtime_jdk: "25"` as in `repos.yaml`; the full `core` test task needs Testcontainers/Docker, but all three regression tests below are plain unit tests)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `jobrunr-schedule-duration-validation` | `61c48de80b5d51dc4b4bd6b88e46760c850b7306` | `9a20480ece6120f7118e71fd47da8cdca080eace` | 2025-07-08 | Fix schedule durationBetweenSchedules validation that sometimes fails | `Schedule.java` (9) | `org.jobrunr.scheduling.ScheduleTest#durationBetweenSchedulesWithCronExpressions` | A | validation anchored `next()` at the wrong instant; instant-vs-duration confusion (re-verified from the first sweep). Parameterized test; the parent method was renamed/split by the patch |
| `jobrunr-scheduleat-vs-schedulein` | `2033fa687c3726aedd4256e0cbedf4f9ab50970f` | `5907de3b58711616bc7f796e361088157f97e400` | 2026-10-26 | fix(core): reject combining scheduleAt and scheduleIn on JobBuilder | `JobBuilder.java` (10) | `org.jobrunr.scheduling.JobBuilderTest#testThatOnlyOneOfScheduleAtOrScheduleInIsAllowed` | A | `scheduleAt` and `scheduleIn` are mutually exclusive builder states |
| `jobrunr-cron-dst-overlap` | `498aaff72c345df4198bbd86e6648f0db76e0761` | `eb25c30c264aed1f5582c7e3a391d70fabd79b08` | 2026-06-24 | Fix Cron expression parsing during DST overlap (#1577) | `CronExpression.java` (28) | `org.jobrunr.scheduling.cron.CronExpressionTest#testCronDuringDst` | A | local-time vs instant confusion across a DST overlap (sibling test in `RecurringJobTest` also added) |

### reactor-core (subproject `reactor-core`, Java 8, branch `main`; `repos.yaml` predicts `checker_jdk_unsupported` — the checker fork's `--add-exports` flags do not exist on a JDK 8 toolchain — so resolve the runtime-JDK/source-level settings before registering either row)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `reactor-windowtimeout-index-wrap` | `c1d508641751d8439f49d6bcbbb555ca0abea195` | `a794eae1d1aacc684133e5124883e922467b8aab` | 2026-06-22 | Fix windowTimeout fair-backpressure index wraparound | `FluxWindowTimeout.java` (4) | `reactor.core.publisher.FluxWindowTimeoutTest#windowTimeoutFairBackpressure_unsentWindowDeliveredAfterIndexWrap` | A | the 20-bit window index wraps 1048575→0, so `>` must be `!=`; the test injects the wrapped state deterministically instead of cycling a million windows (re-verified from the first sweep) |
| `reactor-retrybackoff-fractional` | `cd881ce4a27c401d7d3eb2d84c473334d509daa0` | `d358fb12380768da26928e752180a5868debb9db` | 2025-07-01 | Fix RetryBackoffSpec multiplier handling of fractional values (#4048) | `RetryBackoffSpec.java` (7) | `reactor.util.retry.RetryBackoffSpecTest#companionDelaysRetriesWithFractionalMultiplier` | B | `(long) Math.pow(multiplier, i)` truncates a fractional multiplier (1.5→1); the fix scales in nanos. Virtual-time deterministic test |

### JsonPath (subproject `json-path` as in `repos.yaml`, branch `master`; stale repository — the 2022 parent pins Gradle 6.9.2, which needs an older runtime JDK such as `runtime_jdk: "11"`, and declares source level 1.8)

| Proposed id | Commit (C) | Parent (C-1) | Date | Subject | Prod files (changed lines) | Regression test | Tier | Type-fit / risk note |
|---|---|---|---|---|---|---|---|---|
| `jsonpath-jackson-unwrap-mapvalue` | `66c54c36ab23a722bf41b600b21f70add14120ce` | `678be51709da6542fe97ca44ab71c02435695133` | 2022-05-10 | [#789] Removed `unwrap()` method call from `getMapValue()` method of `JacksonJsonNodeJsonProvider`, to fix inconsistent behaviour of `DocumentContext#map()` (#793) | `JacksonJsonNodeJsonProvider.java` (2) | `com.jayway.jsonpath.JacksonJsonNodeJsonProviderMapperSupportTest#mapMethod_withJacksonJsonNodeJsonProvider_shouldUsingJsonNodeForMappingValues` | B | wrapped `JsonNode` values were unwrapped to raw Java values where the provider's domain is `JsonNode` (re-verified from the first sweep). Parameterized JUnit 4 test |

### Verified alternates (not counted in the 36)

These rows passed the same static verification, but each is blocked by a repo-level issue rather than by the bug itself:

| Repo | Commit (C) | Parent (C-1) | Regression test | Tier | Blocker |
|---|---|---|---|---|---|
| caffeine | `07156f73db8d30736afbe803078faf565c9f0c56` | `b97bd0dd68f676f9fec589cc27fb90818878efe2` | `com.github.benmanes.caffeine.cache.CacheTest#serialize_zeroDurationExpiration` | A | Caffeine is disabled (`suite_timeout`, 900 s build timeout vs the full `@CacheSpec` suite, plus a JDK 25 toolchain need) — see "Disabled for now: caffeine". The bug: `> 0` guards dropped a legitimate zero-duration expiration on serialization round-trip |
| caffeine | `5993fc2ee7a1ce2b9a183f358ddeca4070f3e78e` | `fc44ba1dde66238effbc1bb784ae6e8a2520675a` | `com.github.benmanes.caffeine.cache.AsMapTest#containsValue_brokenCachedEquality` | B | Same suite blocker, plus the fit problem already recorded above: flagging the equals-receiver reversal needs a receiver qualifier on JDK `Object.equals` (`.astub` overlays, not in MVP) |
| caffeine | `94636fd699aa5794be3c6426906ec2f36d9803ae` | `4ab013243d7ace6a92cd074009ac743af1dc6d7f` | `com.github.benmanes.caffeine.cache.TimerWheelTest#advance_fromMinValueAcrossZero` | A | Same suite blocker. Timer-wheel wrap bias off by one at `Long.MIN_VALUE` |
| caffeine | `366b5f353c43f28bccddfead4af7adb304c14c45` | `2ef74967c49cc9035f80aa2a71eb1b20d078da08` | `com.github.benmanes.caffeine.cache.BoundedLocalCacheTest#tryExpireAfterRead_valueChanged_keepsCurrentDuration` | A | Same suite blocker. A read extension computed from the stale value was rebound onto its replacement; deterministic single-threaded test |
| caffeine | `38eaa4b4605cc5489a5c9b961c7760e5d036f21b` | `3afc2ec8a7ecffd53bbb418cdaef295fd5f6b93a` | `com.github.benmanes.caffeine.cache.ExpireAfterAccessTest#oldest_order_withMaximumSize` | A | Same suite blocker; also the heaviest test here (FULL maximum size across many `@CacheSpec` configs), and the method is modified rather than added |
| caffeine | `ace27c077d08213a5f22d45d7adde03ac14e9191` | `e2cdbd6bf60480124eb69866671199c2244b2c09` | `com.github.benmanes.caffeine.cache.BoundedLocalCacheTest#isWeighted_onlyWhenWeightsVary` | B | Same suite blocker. Async caches without a weigher were treated as weighted |
| reactor-core | `33c9d0e627c10c8f186c87459f8b2e74d31a0a93` | `58bfc6d929f102586cb15d197728a321346bd311` | `reactor.core.publisher.SinksTest` (nested `MulticastReplayDuration`) `#lateSubscriberReceivesEventInRetentionTime` | A | Pure units bug (`toMillis()` passed where nanos were expected), but the 2020 parent pins Gradle 6.5.1, which will not run on a modern JDK; nested-class test selection is also unverified |
| reactor-core | `d1d769c7452ba4884058cbfbbe4c5309c53def78` | `8fe5dfce0f1a21cc94acd332683ffa7a75c501cf` | `reactor.core.scheduler.BoundedElasticSchedulerTest#maximumTtl` | A | `ttlSeconds * 1000` overflowing `int` in the constructor. Same 2020 Gradle-era blocker as the row above |
| wiremock | `12d552a6f7f0ba8744e62c00f81980a17bf4d8d0` | `44957fe945a8a4eb2bd24e91738892be573833e6` | `com.github.tomakehurst.wiremock.stubbing.ScenariosTest#keepsTheOrderOfTheRemainingStubsWhenAStubIsRemoved` | C | Failure on the parent is probabilistic: the test inserts 20 stubs with random UUIDs and expects insertion order to survive, which hash order almost surely breaks but does not guarantee — triage's fail-on-C-1 check could flake |
| resilience4j | `21b45b2625d84e30fea79fd40f49c416cb899f68` | `4104cd2566ec7066b9b114ee5c8f4446a999dd35` | `io.github.resilience4j.common.circuitbreaker.configuration.CircuitBreakerConfigurationPropertiesTest#shouldRejectLockFreeTimeBasedWithSize1` | C | Cross-module: production change in `resilience4j-circuitbreaker`, test class in `resilience4j-framework-common`, so it is unclear which subproject an entry should name for the compile/test/checker tasks |

## Selected family expansion (2026-12-15)

Registered in `benchmarks.yaml` together with `test_patch` diffs for commits that
shipped no tests. All entries use `expected_preflight_basis: "blind"`.
`jsqlparser-pivot-functions` (`8359b35a8af9`, #2945) was intentionally not
registered because the commit's own `StatementFeatureVisitorTest.java` has a
malformed parameter list (a later `0d377387` commit fixes only that test file);
`ba9291f1f80f` (#2956, LATERAL VIEW traversal) was registered in the same
traversal family instead.

- **`jsqlparser-ast-traversal`**: `bc16618eaa8f` (source), `4e7467374e1a`,
  `ba9291f1f80f`, `702e79ba598f`, `bb47b9dc1d66`, `7702ff307dc4`,
  `4dff61a27c00`, `9db0ee12535c`, `13a9dda80507`, `f7bf3706d22c`,
  `3822466957f6`, `b95d8e3e4ee0` (test patch
  `benchmarks/jsqlparser-structtype-visitor.diff`), `f417c8f248c7` (test patch
  `benchmarks/jsqlparser-selectdeparser-expression-visitor.diff`).
- **`roaringbitmap-iterator-advance`**: `56b1bba400e9` (source),
  `6a57f8cdcef3`, `88292e088cac`, `ed2c88f313aa`, `1ed0242d1f29`,
  `08b1e4157584`, `37ea47f7c3cc`, `167af56518ce`.
- **`agrona-ascii-encoding`**: `e53c2353335a` (source; test patch
  `benchmarks/agrona-putlongascii-min-value.diff`), `b3249ce355dc`,
  `23a79a202a5c`, `4d75d850cce7`, `318c80e6a70b`, `4b57581590f9`, plus the
  already-registered `agrona-asciiencoding-nonascii-digits` (`59187fa4c9d7`).
- **`cmsx-request-scoped-authorization`**: `1e407e05d989` (source),
  `f9f3d2c4f130`, `95b3fef3b596`, `3292a30dc02a`, `1a909e3b1bcc`; all five
  commits have hand-written test patches (see `benchmarks/cmsx-*.diff`).
- **`jsqlparser-string-literal`**: `95ebda5a6112` (source),
  `8ff4f6488c7c`, `23d3173885ea`, `4e24f0fed9d8`.

Extensions to existing families: `cmsx-timeslot-delete-authorized-user`
(`88dc05c8e30e`, test patch `benchmarks/cmsx-timeslot-delete-authorized-user.diff`)
added to `cmsx-authenticated-vs-authorized-user`;
`roaringbitmap-cow-trim-shared` (`053a40465a8e`),
`roaringbitmap-cow-replace-shared` (`f5791e9cda85`), and
`roaringbitmap-self-inplace-op` (`bdd66cb6a2c8`) added to
`owned-vs-shared-mutation`; `agrona-int2int-replace-missingvalue`
(`2d384db5d137`) added to `agrona-primitive-sentinel`.
