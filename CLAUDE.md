# Marduk - AI Assistant Guide

Marduk is a Spring Boot / Apache Camel application that orchestrates Entur's timetable data import pipeline. It
validates, filters and transforms nothing itself: it moves files between GCS buckets, sends work to other components
over Google PubSub and reacts to their status messages.

`README.md` is the public description of the pipeline (read by data providers and data consumers). Keep it in step
with the code when a pipeline stage, a validation profile or a published folder changes.

Keep Marduk's documentation to orchestration. What Antu validates (rules, severities, XML Schema versions) and what
Ashur filters belong in the README of those repositories; link to them instead of repeating details here.

## Two import pipelines

Two pipelines coexist until the last provider is migrated (target: early 2027).

| | Import pipeline (target) | Legacy import pipeline |
|---|---|---|
| Name in the code | "experimental import" | Chouette |
| Stages | Antu → Nisaba → Servicelinker → Ashur → Antu → flex merge → Antu → publish | Antu → Chouette import / validate / transfer / validate / export → Antu → flex merge → Antu → publish |
| Published files | the delivered files, filtered | regenerated from the Chouette database |
| Code | `routes/experimental/` and the `shouldRunExperimentalImport` branches | `routes/chouette/` |

- A codespace uses the import pipeline when `marduk.experimental-import.enabled` is true **and** the provider has
  `chouetteInfo.enableExperimentalImport` set in the provider register (Baba). The decision is
  `ExperimentalImportHelpers.shouldRunExperimentalImport`.
- "Experimental" is a historical name. In documentation, call the two "import pipeline" and "legacy import pipeline".
- Do not add features to the legacy pipeline. When a change touches a shared stage (pre-validation, merge,
  publication, nightly validation), check both branches.
- The provider flag is read again at every stage, not once per import. Toggling it while an import is in flight
  sends the remaining stages down the other branch, where the expected input file does not exist.

## Import pipeline: stage → code

| Stage | Entry point | Message / header |
|---|---|---|
| File received, classified, DSJ upgrade | `routes/file/`, `NetexDsjUpgradeRouteBuilder` | `ProcessFileQueue` |
| Pre-validation request | `FileClassificationRouteBuilder` (`direct:setNetexValidationProfile`) | `AntuNetexValidationQueue`, stage `VALIDATION_STAGE_PREVALIDATION` |
| Every Antu answer | `AntuNetexValidationStatusRouteBuilder` (`direct:antuNetexValidationComplete`) | `AntuNetexValidationStatusQueue`, body `started` / `ok` / `failed` / `timeout` |
| Archive of the delivery | `direct:uploadOriginalDatasetToNisaba` | Nisaba exchange bucket |
| Service links | `ServicelinkerEnrichmentStatusRouteBuilder` | `ServicelinkerInboundQueue` → `ServicelinkerStatusQueue` |
| Filtering | `direct:ashurNetexFilterAfterPreValidation`, `AshurFilteringStatusRouteBuilder` | `FilterNetexFileQueue` → `FilterNetexFileStatusQueue`, profile `StandardImportFilter` |
| Validation of the filtered dataset | `direct:triggerAntuPostValidation` | stage `VALIDATION_STAGE_EXPORT_NETEX_POSTVALIDATION` |
| Merge with flexible lines | `NetexMergeChouetteWithFlexibleLineExportRouteBuilder` | `ChouetteMergeWithFlexibleLinesQueue` |
| Validation of the merged dataset | `direct:antuMergedNetexPostValidation` | stage `VALIDATION_STAGE_EXPORT_MERGED_POSTVALIDATION`, profile `TimetableFlexibleTransportMerging` |
| Publication and follow-ups | `PublishMergedNetexRouteBuilder` | `PublishMergedNetexQueue` → `Otp2GraphBuildQueue`, Damu, notification |
| Blocks export | `ExportNetexBlocksQueueRouteBuilder` | `ExportNetexBlocksQueue`, profile `IncludeBlocksAndRestrictedJourneysFilter` |
| Nightly revalidation | `ChouetteValidationRouteBuilder` (`antu-nightly-prevalidation-quartz`) | stage `VALIDATION_STAGE_NIGHTLY_VALIDATION` |

`AntuNetexValidationStatusRouteBuilder` is the hub: one `choice()` on the validation stage header, with a branch per
pipeline for the stages they share. Start there when tracing what happens after a validation.

Several names still say "Chouette" although both pipelines use them (`ChouetteMergeWithFlexibleLinesQueue`,
`CHOUETTE_REFERENTIAL`, `ChouetteValidationRouteBuilder` for the nightly trigger, `ChouetteInfo`). Do not infer the
pipeline from a name.

## Things that are easy to break

- **`rb_` prefix.** Until the pre-validation status is sent, `DATASET_REFERENTIAL` / `CHOUETTE_REFERENTIAL` hold the
  bare codespace; `direct:ashurNetexFilterAfterPreValidation` then prefixes both with `rb_`. The order matters: the
  links to the Antu report in the operator portal depend on the unprefixed value. This is why the pre-validation
  branches end with `.stop()`.
- **Correlation id in blob paths.** The import pipeline has no equivalent of Chouette's per-referential lock, so every
  intermediate path contains the correlation id (`ExperimentalImportHelpers.pathTo...`). A new intermediate file must
  follow the same rule, or two imports of one codespace overwrite each other.
- **Merge triggered from the flexible side.** A flexible dataset import carries its own correlation id, so the merge
  cannot find the Ashur output under that id and falls back to the stable path `latest-without-blocks`. That path must
  never receive the output of the blocks profile.
- **Filtering report check.** `AshurFilteringReportValidator` fails the job (`FILTERING_PROFILE_MISMATCH`) when the
  report of a standard filtering names another profile or counts `Block` entities. It protects the public export from
  receiving blocks and non-public journeys; do not weaken it.
- **Servicelinker is not blocking.** A `failed` status continues to Ashur with the original file. Linking is skipped
  when `servicelinker.linkingEnabled` is false or the provider's `generateMissingServiceLinksForModes` is an empty set
  (`null` means all modes).
- **Nightly revalidation** reuses the last successfully pre-validated delivery
  (`last-prevalidated-files/`) and does not upload it to Nisaba again.
- **Nested `choice()` in Camel 4.** `endChoice()` pops one level only. Every nested `choice()` / `filter()` inside a
  `when()` must be closed with `.end()` before `.endChoice()`, otherwise the following `when`s attach to the inner
  block without any error. Prefer a sub-route over nesting.
- **PubSub** delivers at least once and out of order. Status handlers must tolerate duplicates and reordering.
- `ashur.filteringEnabled` exists in the Helm values and the config map but is read nowhere in the Java code.

## Validation profiles

Set in the `EnturValidationProfile` header: `Timetable` (default), `TimetableSweden`, `TimetableFinland` (by codespace,
`direct:setNetexValidationProfile`), `TimetableFlexibleTransport` (Uttu export), `ImportTimetableFlexibleTransport`
(uploaded flexible dataset), `TimetableFlexibleTransportMerging` (merged dataset). Rules and severities live in Antu
and netex-validator-java.

## Other areas

- `routes/netex/NetexDsj*`: upgrade of uploaded NeTEx 1.15 deliveries to the 1.16 `DatedServiceJourney` structure, for the
  codespaces listed in `netex.dsj.codespaces`.
- `routes/flexlines/`: flexible transport datasets from Uttu or uploaded by the provider.
- `routes/otp/otp2/`: OTP2 graph builds (Kubernetes jobs), base and candidate graphs.
- `routes/osm/`: nightly check of the OSM extract checksum; the graph builder downloads the data itself.
- `routes/gtfs/`, `DamuExportGtfsStatusRouteBuilder`: GTFS export by Damu and the merged GTFS.
- `rest/`, `api/`: admin API and timetable API (OpenAPI specifications in `api/`).
- `routes/status/`: `JobEvent`, sent to the job status service (Nabu) and shown in the operator portal.

## External components

| Component | Role | Exchange with Marduk |
|---|---|---|
| Antu | NeTEx validation | PubSub, Antu exchange bucket |
| Ashur (netex-tools) | filtering of the delivered dataset | PubSub, Ashur exchange bucket |
| Servicelinker | adds missing `ServiceLink`s | PubSub, Servicelinker exchange bucket |
| Nisaba | announces deliveries on Kafka | Nisaba exchange bucket |
| Chouette (legacy) | timetable database, import / export | REST, job polling |
| Damu | NeTEx → GTFS | PubSub |
| Uttu / Enki | flexible transport editor (Nplan) | exchange bucket |
| Baba / Nanna | provider register | REST, cached in `ProviderRepository` |
| Nabu | job status | PubSub |
| OTP2 graph builder | journey planner graph | Kubernetes jobs, graph bucket |

## Conventions

- Routes: one `*RouteBuilder` per concern, `routeId` in lowercase-with-hyphens, log lines prefixed with
  `correlation()`.
- Header and queue names come from `Constants.java`; do not inline strings.
- Every stage reports `PENDING` / `STARTED` / `OK` / `FAILED` with `JobEvent.providerJobBuilder(...)` followed by
  `direct:updateStatus`. A stage that ends without a status leaves the job hanging in the operator portal.
- No provider-specific logic in the code; behaviour per provider comes from the provider register or from a
  configuration property that lists codespaces.
- Uploaded files are deduplicated by name and checksum (`IdempotentRepositoryService`, PostgreSQL).

## Build and test

```bash
./mvnw clean package          # build
./mvnw test                   # all tests
./mvnw test -Dtest=ClassName  # one test class
```

- There is no prettier / formatting profile in this repository.
- Integration tests use Testcontainers (PostgreSQL, PubSub emulator); Docker must be running.
- Local run: see "Local environment configuration" in `README.md`. The application waits at startup until the
  provider register answers.
