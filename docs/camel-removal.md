# Removing Apache Camel from marduk

The general method, the patterns and the pitfalls shared by every RoR migration off Camel are in the RFC
[entur/ror-tasks#48](https://github.com/entur/ror-tasks/issues/48) (Entur internal). This file keeps only
what is specific to marduk: what replaced the routes, and which differences are deliberate. Read it before
concluding that something in the current code looks wrong.

## What replaced what

| Was | Is |
| --- | --- |
| `Exchange` | `MardukMessage`, with a case-insensitive header map that keeps the original spelling |
| 22 `google-pubsub:` consumers | `MardukPubSubConsumer` on `AbstractEnturGooglePubSubConsumer`; one class per former route builder |
| `to("google-pubsub:...")`, `interceptSendToEndpoint` | `MardukPubSubPublisher`, `PubSubAttributes.toAttributes` |
| `master:` via `singletonFrom()`, ten Leases | `LeaderElection` on one Kubernetes Lease, gating `@Scheduled` methods only |
| quartz | `@Scheduled` on the `taskScheduler` from `SchedulingConfig` |
| aggregators, `IdleRouteAggregationMonitor`, `checkAggregation` | `BatchedRequests` (Postgres, `V3__Batched_requests.sql`) and `BatchRunner` |
| `errorHandler(defaultErrorHandler()...)` | `RetryPolicy` around Chouette HTTP and blob calls only |
| `idempotentConsumer` + `IdempotentFileFilterRoute` | `DuplicateFileFilter` |
| REST DSL over `platform-http` | `AdminRestController`, `AdminExternalRestController`, `HealthController`; springdoc at the same paths |
| routing slip `toD("${header...RoutingDestination}")` | `ChouetteJobResultHandler`, keyed by the same literals |
| `direct:updateStatus` | `JobEventPublisher` |
| `delay().asyncDelayed()` on Chouette polls | `ChouetteJobPoller`, rescheduled on the `taskScheduler` |
| `streamCaching` on uploads and downloads | temp files owned by `TimetableFileUploader`, `OsmMapFetcher`, `ChouetteClient.downloadTo` |
| Camel's shutdown timeout | `InFlightWork` + `PubSubDrain` |

Every route builder was deleted in the same change that replaced it, so a route and a consumer never read
the same subscription. Routes added on master while the branch was open were ported to the class that
replaced them, not reintroduced.

## Marduk-specific facts the design rests on

- **Production ran 3 in-process retries.** `marduk.camel.redelivery.max` was never set, so the code default
  applied; the tests set 0. `RetryPolicy` keeps the 5, 15, 45 s schedule but wraps single repeatable calls,
  because the error handler re-ran whole routes and repeated job events and Chouette submissions. The
  property names keep `camel` because both versions read them.
- **The Chouette routing slip is a wire format.** Poll messages republish every 30 s for up to 3000 polls
  and carry `direct:processImportResult`, `direct:processValidationResult`,
  `direct:processNetexExportResult`, `direct:processNetexBlocksExportResult` or
  `direct:processTransferExportResult`. They stay accepted; `WireContractTest` fails if one stops being
  handled.
- **`Authorization` never reaches an outbound call or message.** Camel's case-insensitive headers stripped
  HTTP/2's lowercase `authorization` before Chouette calls, and its attribute mapping dropped
  `Authorization`, `breadcrumbId` and values over 1024 characters. `MardukMessage` and `PubSubAttributes`
  keep both, and filter the `camel` and `goog` prefixes (old pods' messages carry `Camel*` attributes during
  a rollout).
- **Ten leaders, not one.** camel-master named one Lease per lock group. The fabric8 `LeaderElector` renews
  with PATCH, so `rbac.yaml` gained `patch`; without it leadership is acquired once and then flaps.
  `kubernetes-client` is declared explicitly because it used to arrive through `camel-kubernetes-starter`.
- **No consumer is leader-gated.** All 22 consume on both pods (`forceReplicas: 2`, no HPA); leadership
  gates only the scheduled work.
- **The probes target `/services/health`**, which must keep answering `OK` as `text/plain`.

## The aggregators are rows

The OTP2 graph builds and the merged GTFS export store each request in `batched_request` and ack at once. A
leader-gated tick claims all waiting rows with an `UPDATE`, runs the job for the newest request, and deletes
the rows, or clears the claim if the job throws.

- The merged GTFS export propagates a failure, so it is retried. Both OTP2 builds report FAILED and return,
  so their rows are consumed, as the routes' `doCatch` then `stop()` did. A failed copy of a finished graph
  propagates; a failed promotion is retried in place (`otp2.graph.promotion.*`) and reported FAILED without
  rebuilding.
- The OTP2 ticks run every 5 s, as the idle monitor did; below 100 requests that monitor was the only
  completion trigger. The GTFS export keeps `aggregation.completionSize` and
  `gtfs.export.aggregation.timeout`.
- Only the five headers `HeaderPreservingGroupedMessageAggregationStrategy` kept reach damu;
  `MergedGtfsExport` copies them onto a fresh message.
- Serving the GTFS batch is `synchronized`, replacing the pool of one that serialised it.
- No ack extension is needed any more; the 4 h `maxAckExtensionPeriod` on three OTP2 subscriptions is gone.
- A pod that dies between claim and delete strands its rows; see the debug note in `CLAUDE.MD`.

## Deliberate behaviour changes

- A `wireTap` (NeTEx export notification) is a synchronous call on a copy of the message; its failure now
  fails the publication.
- A generated correlation id reaches the log lines after it, and every admin action carries a correlation
  id and a username.
- An unrecognised damu export status is logged, still dropped.
- The quartz lenient-fire-time guard is gone; `@Scheduled` has no resume to guard against.
- `autoStartup` flags gate the schedule, not the operation, so the admin endpoints stay usable.
- Authorization is checked before the provider is looked up, on every endpoint.
- No endpoint declares `produces`: Spring MVC enforces it and Ninkasi sends `Accept: application/json` to
  text/plain endpoints. `AdminRestControllerIntegrationTest` rejects any new JSON-incompatible mapping.
- `POST /services/timetable_admin/upload/{codespace}` answers `application/json`, which its body always was.
- `ERROR_NETEX_EXPORT_EMPTY` is set whenever Chouette reports it, not only without a validation report.
- The post-validation profile is chosen once.
- `errorHandler(noErrorHandler())` on import submission is gone: a nack re-reads the dataset from the blob
  store.
- Poll log lines no longer name the PubSub message id.
- The three dead `line_statistics` endpoints answer 404 instead of 500.
- File listings keep epoch-millis timestamps (`@JsonFormat(shape = NUMBER)`); field order inside objects
  changed.
- `/services/**` runs on Tomcat's threads; `spring.task.execution.pool.core-size` and
  `spring.mvc.async.request-timeout` are gone.
- OSM: the checksum is stored only after the build is triggered, not before.

### Chosen divergences from master

- An invalid `clean` filter answers 400, not 500.
- `IllegalArgumentException` is 400 on the admin API, but still 500 on the partner API, because its
  published spec documents only 200, 401, 403, 404 and 500.
- CR and LF are stripped from caller-supplied strings where they enter (`Utils.singleLine`), so the stripped
  value is also what becomes a blob path or a Chouette parameter. The graph control reason is kept as given.

### Preserved even though it looks wrong

- Merged GTFS reports `STATUS_MERGE_STARTED` under a new correlation id while `OK` and `FAILED` reuse the
  incoming one.
- Chouette NeTEx export and validation report `PENDING` before resolving the referential, so admin-triggered
  ones reach nabu with a null referential on that first event.
- `checkScheduledJobsBeforeTriggeringNextAction` queries `timetableAction=`, which Chouette probably ignores.
- Two job events are built and never reported (`startDamuGtfsExport`, the cancelled Ashur filtering).
- A missing referential on merged GTFS `OK`/`FAILED` makes the message nack.

## Running it

- **Consumers**: `spring.cloud.gcp.pubsub.subscriber.executor-threads=22` and
  `max-outstanding-element-count=1`, globally, keeping one message per subscription per pod as Camel did.
  `entur.pubsub.consumer.retry.delay=1000`, not 0, because `MardukAggregateGtfsStatusQueue` has no
  `retry_policy`.
- **Shutdown**: subscriber close (10 s per busy subscriber), then the 60 s drain at phase `MAX_VALUE`, then
  graceful HTTP shutdown (30 s), then bean destruction, against `terminationGracePeriodSeconds: 180`.
- **Chouette polls**: the poll message is acked before the 30 s delay. The pending republish is registered
  with the drain, so a graceful shutdown keeps the chain; a hard kill inside the delay loses one poll and the
  import stalls silently in STARTED. Recovery: re-trigger from Ninkasi.
- **Duplicate uploads**: `DuplicateFileFilter`'s check-then-insert is not atomic; the primary key and the
  unique index on `(processorname, digest)` are. The loser's insert fails and its redelivery reports the
  duplicate.
- **Cron**: the ConfigMap renders quartz and Spring spellings from one helm value (`replace "+" " "`).
  `CronScheduleTest` checks every cron in helm and every default in a `@Scheduled` annotation; Spring rejects
  quartz's bare `/5`. `osm.fetchCronSchedule` is hourly, not daily.
- **Logs**: `breadcrumb` is still emitted, always empty, so the log schema does not change in this release.

## What the wire contract test pins

`WireContractTest` reads values reflectively and compares them exhaustively, so adding a constant fails as
loudly as changing one: every string constant in `Constants`, `JobEvent`, `MardukQueues` and the two damu
status consumers; every constant of `JobEvent.State`, `JobDomain`, `TimetableAction`, `FileType` and
Chouette's `Status`; the JSON of `JobEvent` (`eventTime` as epoch seconds with nanoseconds); the five
routing-slip literals; and every queue-shaped string literal in `src/main/java`.
`FILTERING_PROFILE_AS_IS` and `FILTERING_NETEX_SOURCE_CHOUETTE` are unreferenced but kept: they are values
ashur understands.

## Rollback

`git revert` plus redeploy and `helm rollback` both work. An image-only rollback also works, because:

- the ConfigMap keeps the whole `camel.*` block, including `camel.cluster.kubernetes.enabled`;
- the cron values render in both spellings;
- `spring.flyway.ignore-migration-patterns=*:missing` lets the old jar start with `V3` applied. It must ship
  in the same release as `V3__Batched_requests.sql` or earlier, never after. The table is harmless to the
  old version.

## Open from review

- `BatchRunner` serialises exclusion groups with a JVM-local semaphore, which does not hold across a lease
  handover.
- With `gtfs.export.autoStartup=false`, a size-complete batch whose last request lands on a follower waits
  for the next request.
- `TestApp` replaces Boot's exclude filters, so one test's `@TestConfiguration` reaches every Spring test.
  Restoring `TypeExcludeFilter` needs every Spring test to get its own authorization bean.
- Not set: `entur.pubsub.consumer.break-liveness-on-terminal-failure`.

## Cleanup release

After a week in production: delete the `camel.*` ConfigMap block, the quartz-spelled cron keys, and the
`marduk-leaders` ConfigMap and old per-route Lease objects by hand.
