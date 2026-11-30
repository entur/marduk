package no.rutebanken.marduk.otp;

import no.rutebanken.marduk.batch.BatchRunner;
import no.rutebanken.marduk.batch.BatchedRequests;
import no.rutebanken.marduk.domain.BlobStoreFiles;
import no.rutebanken.marduk.graph.Otp2GraphControlService;
import no.rutebanken.marduk.graph.Otp2GraphControlService.Promotion;
import no.rutebanken.marduk.pipeline.MardukMdc;
import no.rutebanken.marduk.pipeline.MardukMessage;
import no.rutebanken.marduk.pipeline.RetryPolicy;
import no.rutebanken.marduk.routes.otp.otp2.Otp2NetexGraphBuilder;
import no.rutebanken.marduk.routes.status.JobEvent;
import no.rutebanken.marduk.routes.status.JobEventPublisher;
import no.rutebanken.marduk.services.MardukInternalBlobStoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static no.rutebanken.marduk.Constants.CHOUETTE_REFERENTIAL;
import static no.rutebanken.marduk.Constants.OTP2_GRAPH_OBJ_PREFIX;

/**
 * Builds the full OTP2 graph: the street graph loaded back in, plus every provider's transit data.
 *
 * <p>Replaces {@code Otp2NetexGraphRouteBuilder}. The two queues it consumed are now
 * {@link Otp2NetexGraphBuildConsumer} and {@link Otp2NetexGraphCandidateBuildConsumer}, which record a
 * request and return; this serves whatever has accumulated.
 *
 * <p>A candidate build skips the merged NeTEx export and does not publish a build report - it exists to find
 * out whether a new graph builder can build at all. That is what the {@code RutebankenOtpBuildCandidate}
 * exchange property decided. Whether a finished graph becomes current, candidate or not, is up to
 * {@link Otp2GraphControlService#promoteBuiltGraph}.
 */
@Component
public class Otp2NetexGraphBuild {

    /** Batch kinds. The two aggregations were separate, so they stay separate here. */
    public static final String KIND = "otp2-netex-graph";
    public static final String CANDIDATE_KIND = "otp2-netex-graph-candidate";

    /**
     * Both kinds, so a production build and a candidate build cannot overlap - they share the merged NeTEx
     * export and the versioned graph pointer. Named after the route both aggregate controllers were
     * registered under, which is what serialised them under Camel.
     */
    public static final String EXCLUSION_GROUP = "otp2-remote-netex-graph-build";

    private static final Logger LOGGER = LoggerFactory.getLogger(Otp2NetexGraphBuild.class);

    private final BatchRunner batchRunner;
    private final Otp2NetexGraphBuilder graphBuilder;
    private final Otp2MergedNetexExport mergedNetexExport;
    private final MardukInternalBlobStoreService internalBlobStore;
    private final Otp2GraphControlService graphControl;
    private final Otp2GraphWorkDirectory workDirectory;
    private final JobEventPublisher jobEvents;
    private final RetryPolicy retryPolicy;
    private final RetryPolicy promotionRetryPolicy;
    private final String otpGraphsBucketName;
    private final String otpReportContainerName;
    private final boolean scheduleEnabled;

    public Otp2NetexGraphBuild(
            BatchRunner batchRunner,
            Otp2NetexGraphBuilder graphBuilder,
            Otp2MergedNetexExport mergedNetexExport,
            MardukInternalBlobStoreService internalBlobStore,
            Otp2GraphControlService graphControl,
            Otp2GraphWorkDirectory workDirectory,
            JobEventPublisher jobEvents,
            RetryPolicy retryPolicy,
            @Value("${blobstore.gcs.graphs.container.name:otp-graphs}") String otpGraphsBucketName,
            @Value("${blobstore.gcs.otpreport.container.name}") String otpReportContainerName,
            @Value("${otp2.graph.promotion.max.redeliveries:2}") int promotionMaxRedeliveries,
            @Value("${otp2.graph.promotion.redelivery.delay:10000}") long promotionRedeliveryDelay,
            @Value("${otp2.graph.build.autoStartup:true}") boolean scheduleEnabled) {
        this.batchRunner = batchRunner;
        this.graphBuilder = graphBuilder;
        this.mergedNetexExport = mergedNetexExport;
        this.internalBlobStore = internalBlobStore;
        this.graphControl = graphControl;
        this.workDirectory = workDirectory;
        this.jobEvents = jobEvents;
        this.retryPolicy = retryPolicy;
        // The route's own onException: useExponentialBackOff() with Camel's default multiplier of 2, and the
        // RedeliveryPolicy default cap
        this.promotionRetryPolicy =
                new RetryPolicy(promotionMaxRedeliveries, promotionRedeliveryDelay, 2, 60000);
        this.otpGraphsBucketName = otpGraphsBucketName;
        this.otpReportContainerName = otpReportContainerName;
        this.scheduleEnabled = scheduleEnabled;
    }

    /**
     * Five seconds, matching how often {@code quartz://marduk/checkAggregation} poked the idle-route check
     * that completed the aggregation. {@code fixedDelay} rather than {@code fixedRate}, so a tick never
     * starts while a build from the previous one is still running.
     *
     * <p>{@code autoStartup} gates the schedule and nothing else, so the admin endpoint that publishes a
     * build request still works and the request waits until the schedule is switched back on.
     */
    @Scheduled(fixedDelayString = "${otp2.graph.build.batch.interval.ms:5000}", scheduler = "graphBuildScheduler")
    void buildOnSchedule() {
        runBatch(KIND, false);
    }

    @Scheduled(fixedDelayString = "${otp2.graph.build.batch.interval.ms:5000}", scheduler = "graphBuildScheduler")
    void buildCandidateOnSchedule() {
        runBatch(CANDIDATE_KIND, true);
    }

    /**
     * Claims and serves one batch.
     *
     * <p>Over the whole batch, not just its newest request: the build reports status per provider for
     * <em>every</em> request in it, which is what {@code direct:sendStatusForOtp2NetexJobs} did by splitting
     * the aggregated message list.
     */
    private void runBatch(String kind, boolean candidate) {
        if (!scheduleEnabled) {
            return;
        }
        batchRunner.runOverWholeBatch(EXCLUSION_GROUP, kind, batch -> build(batch, candidate));
    }

    /**
     * Builds one graph for the whole batch.
     *
     * <p>A build that fails is reported as FAILED and returns, so its requests are consumed rather than
     * retried - the route's {@code doCatch(Exception)} followed by {@code stop()}. A failure anywhere else,
     * in the merged export or in publishing the finished graph, propagates and the batch is retried on the
     * next tick, which is also what the route did by leaving those steps outside the {@code doTry}.
     */
    void build(BatchedRequests.Batch batch, boolean candidate) {
        // The batch's own message, not one of its requests: the graph job and the log lines belong to the
        // batch, while every request in it keeps the correlation id its provider's job was reported under.
        MardukMessage request = batch.aggregate();
        MardukMdc.set(request);

        String timestamp = Otp2GraphWorkDirectory.timestamp();
        reportGraphJob(request, timestamp, JobEvent.State.STARTED);
        reportProviderJobs(batch, JobEvent.State.STARTED);

        String workDir = workDirectory.path(timestamp);
        LOGGER.info("Starting OTP2 graph building in remote directory {}.", workDir);

        if (!candidate && !mergedNetexExport.export(request)) {
            // No stop place export, so there is nothing to build a graph from. The route's .stop() aborted
            // here too, which leaves the graph job reported as STARTED and never concluded.
            return;
        }

        LOGGER.info("Building OTP2 graph...");
        try {
            graphBuilder.build(workDir, timestamp, candidate);
            LOGGER.info("Done building new OTP2 graph.");
            reportProviderJobs(batch, JobEvent.State.OK);
        } catch (RuntimeException e) {
            LOGGER.error("OTP2 Graph building failed: {}", e.getMessage(), e);
            reportGraphJob(request, timestamp, JobEvent.State.FAILED);
            reportProviderJobs(batch, JobEvent.State.FAILED);
            workDirectory.delete(workDir);
            return;
        }

        publish(request, candidate, timestamp, workDir);
        LOGGER.info("Done with OTP2 graph building.");
    }

    private void publish(MardukMessage request, boolean candidate, String timestamp, String workDir) {
        String filePrefix = workDir + "/" + OTP2_GRAPH_OBJ_PREFIX;
        BlobStoreFiles.File built = internalBlobStore.findBlob(filePrefix);
        if (built == null) {
            throw new IllegalStateException("No OTP2 graph matching the file prefix " + filePrefix);
        }
        LOGGER.info("Found OTP2 graph named {} matching file prefix {}", built.getFileNameOnly(), filePrefix);

        Otp2GraphPublishing.NetexGraph paths =
                Otp2GraphPublishing.netexGraph(workDir, timestamp, built.getFileNameOnly());
        internalBlobStore.copyBlobToAnotherBucket(paths.builtPath(), otpGraphsBucketName, paths.publishedPath());
        LOGGER.info("Done copying new OTP2 graph: {}", paths.builtPath());

        // Copied before the promotion, so the report of a production build is there even if the graph is not
        // promoted
        if (!candidate) {
            copyBuildReport(workDir, paths.reportVersion());
        }

        Promotion promotion = promote(paths, candidate);
        LOGGER.info("OTP2 graph {} promotion: {}", paths.publishedPath(), promotion);

        // A graph that is deliberately not promoted (pinned, older than the current graph, a candidate behind a
        // production build) is a successful build; one whose promotion failed is published but used by nothing
        reportGraphJob(request, timestamp, promotion == Promotion.FAILED ? JobEvent.State.FAILED : JobEvent.State.OK);
        workDirectory.delete(workDir);
    }

    /**
     * Retried on its own, because it is cheap next to the build. A persistent failure leaves the graph
     * published but not current, available for rollout, instead of failing the publication, which would
     * rebuild the graph from scratch.
     */
    private Promotion promote(Otp2GraphPublishing.NetexGraph paths, boolean candidate) {
        try {
            return promotionRetryPolicy.call("Promotion of the OTP2 graph " + paths.publishedPath(),
                    () -> graphControl.promoteBuiltGraph(
                            paths.publishedPath(), paths.compatibilityVersion(), candidate, paths.reportVersion()));
        } catch (RuntimeException e) {
            LOGGER.error("The promotion of the OTP2 graph {} failed, the graph is published but not current: {}",
                    paths.publishedPath(), e.getMessage(), e);
            graphControl.recordPromotionFailure(paths.publishedPath(), paths.compatibilityVersion(), e);
            return Promotion.FAILED;
        }
    }

    /** The report is not critical: a copy that still fails after the retries leaves the build without one. */
    private void copyBuildReport(String workDir, String reportVersion) {
        LOGGER.info("Copying OTP2 graph build reports to gs://{}/{}", otpReportContainerName, reportVersion);
        try {
            retryPolicy.run("Copy of the OTP2 graph build reports",
                    () -> internalBlobStore.copyAllBlobs(workDir + "/report", otpReportContainerName, reportVersion));
            LOGGER.info("Done copying OTP2 graph build reports.");
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to copy the OTP2 graph build reports to gs://{}/{}, the graph is published without a report: {}",
                    otpReportContainerName, reportVersion, e.getMessage(), e);
        }
    }

    /** The graph job's correlation id is the build timestamp, not the request's. */
    private void reportGraphJob(MardukMessage request, String timestamp, JobEvent.State state) {
        jobEvents.reportSystemJob(request, builder -> builder
                .jobDomain(JobEvent.JobDomain.GRAPH)
                .action(JobEvent.TimetableAction.OTP2_BUILD_GRAPH)
                .state(state)
                .correlationId(timestamp));
    }

    /**
     * Reports the build against every request that came from a provider's import, so an operator sees their
     * dataset reach the graph. A request with no referential - an admin-triggered build, or one following a
     * base graph build - is not a provider's job and is skipped, as the route's filter did.
     */
    private void reportProviderJobs(BatchedRequests.Batch batch, JobEvent.State state) {
        for (MardukMessage request : batch.requests()) {
            if (request.getHeader(CHOUETTE_REFERENTIAL) == null) {
                continue;
            }
            jobEvents.reportProviderJob(request, builder -> builder
                    .timetableAction(JobEvent.TimetableAction.OTP2_BUILD_GRAPH)
                    .state(state));
        }
    }
}
