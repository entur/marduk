/*
 * Licensed under the EUPL, Version 1.2 or – as soon they will be approved by
 * the European Commission - subsequent versions of the EUPL (the "Licence");
 * You may not use this work except in compliance with the Licence.
 * You may obtain a copy of the Licence at:
 *
 *   https://joinup.ec.europa.eu/software/page/eupl
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the Licence is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the Licence for the specific language governing permissions and
 * limitations under the Licence.
 *
 */

package no.rutebanken.marduk.routes.otp.otp2;

import no.rutebanken.marduk.exceptions.MardukException;
import no.rutebanken.marduk.routes.BaseRouteBuilder;
import no.rutebanken.marduk.routes.file.RawZipMerger;
import no.rutebanken.marduk.routes.status.JobEvent;
import org.apache.camel.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.LoggingLevel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static no.rutebanken.marduk.Constants.*;

/**
 * Route combining netex exports per provider with stop place export, and optionally a fare zone export, for a common
 * netex export for Norway.
 */
@Component
public class Otp2NetexExportMergedRouteBuilder extends BaseRouteBuilder {

    private static final String MERGED_NETEX_SUBFOLDER = "/result";

    /**
     * The downloaded per-provider exports, by file name.
     */
    private static final String PROP_PROVIDER_ARCHIVES = "RutebankenNetexExportProviderArchives";
    /**
     * The stop place export.
     */
    private static final String PROP_STOPS_ARCHIVE = "RutebankenNetexExportStopsArchive";
    /**
     * The fare zone export, when configured.
     */
    private static final String PROP_FARE_ZONES_ARCHIVE = "RutebankenNetexExportFareZonesArchive";
    /**
     * The per-provider export file names to aggregate, read once at the start of the export.
     */
    private static final String PROP_PROVIDER_EXPORT_FILES = "RutebankenNetexExportProviderExportFiles";
    @Value("${otp2.netex.export.download.directory:files/netex/merged-otp2}")
    private String localWorkingDirectory;

    @Value("${netex.export.stop.place.blob.path:tiamat/Full_latest.zip}")
    private String stopPlaceExportBlobPath;

    /**
     * Fare zone export added to the aggregated export, for instance {@code farezones/Current_latest.zip}. Empty to
     * leave it out.
     */
    @Value("${netex.export.fare.zone.blob.path:}")
    private String fareZoneExportBlobPath;

    @Value("${netex.export.fare.zones.file.prefix:_farezones}")
    private String netexExportFareZonesFilePrefix;

    @Value("${netex.export.file.path:netex/rb_norway-aggregated-netex.zip}")
    private String netexExportMergedFilePath;

    @Value("${netex.export.stops.file.prefix:_stops}")
    private String netexExportStopsFilePrefix;

    /**
     * Fail the aggregated export when two archives contribute an entry under the same name, instead of keeping the
     * last one as the previous implementation silently did.
     */
    @Value("${netex.export.merged.fail.on.duplicate.entry:false}")
    private boolean failOnDuplicateEntry;

    @Override
    public void configure() throws Exception {
        super.configure();

        from("direct:otp2ExportMergedNetex")
                .log(LoggingLevel.INFO, getClass().getName(), correlation() + "Start export of merged Netex file for Norway for OTP2")

                .setProperty(FOLDER_NAME, simple(localWorkingDirectory + "/${header." + CORRELATION_ID + "}_${date:now:yyyyMMddHHmmssSSS}"))

                .process(this::setProviderExportFiles)
                .process(e -> e.setProperty(PROP_PROVIDER_ARCHIVES, new ConcurrentHashMap<String, byte[]>()))

                .process(e -> JobEvent.systemJobBuilder(e).jobDomain(JobEvent.JobDomain.TIMETABLE_PUBLISH).action(JobEvent.TimetableAction.EXPORT_NETEX_MERGED).fileName(netexExportStopsFilePrefix).state(JobEvent.State.STARTED).newCorrelationId().build())
                .to(ExchangePattern.InOnly, "direct:updateStatus")

                .setHeader(Exchange.FILE_PARENT, simple("${exchangeProperty."+FOLDER_NAME+"}"))
                .to("direct:cleanUpLocalDirectory")

                .doTry()
                .to("direct:otp2FetchStopsNetexExport")
                .to("direct:otp2FetchFareZonesNetexExport")
                .to("direct:otp2FetchLatestProviderNetexExports")
                .to("direct:otp2MergeNetex")
                // Use wire tap to avoid replacing body
                .wireTap("direct:otp2ReportExportMergedNetexOK")
                .end()
                .log(LoggingLevel.INFO, getClass().getName(), correlation() + "Completed export of merged Netex file for Norway for OTP2")
                .doFinally()
                // the OTP graph build runs next in the same exchange and lasts much longer than this export
                .process(this::releaseArchives)
                .to("direct:cleanUpLocalDirectory")
                .end()
                .routeId("otp2-netex-export-merged-route");

        from("direct:otp2ReportExportMergedNetexOK")
                .process(e -> JobEvent.systemJobBuilder(e).state(JobEvent.State.OK).build())
                .to(ExchangePattern.InOnly, "direct:updateStatus")
                .routeId("otp2-netex-export-merged-report-ok");

        from("direct:otp2FetchLatestProviderNetexExports")
                .log(LoggingLevel.DEBUG, getClass().getName(), correlation() + "Fetching netex files for all providers.")
                .process(e -> e.getIn().setBody(e.getProperty(PROP_PROVIDER_EXPORT_FILES)))
                // the downloads are network-bound and independent; the archives are merged afterwards in the order
                // of PROP_PROVIDER_EXPORT_FILES, so the aggregated export does not depend on the completion order
                .split(body()).parallelProcessing().executorService("netexAggregationExecutorService")
                .to("direct:otp2FetchProviderNetexExport")
                .routeId("otp2-netex-export-fetch-latest-per-provider");


        from("direct:otp2FetchProviderNetexExport")
                .log(LoggingLevel.DEBUG, getClass().getName(), correlation() + "Fetching " + BLOBSTORE_PATH_OUTBOUND + "netex/${body}")
                .setProperty("fileName", body())
                .setHeader(FILE_HANDLE, simple(BLOBSTORE_PATH_OUTBOUND + "netex/${exchangeProperty.fileName}"))
                .to("direct:getBlob")
                .choice()
                .when(body().isNotEqualTo(null))
                .process(this::recordProviderArchive)
                .otherwise()
                .log(LoggingLevel.WARN, getClass().getName(), correlation() + "${header." + FILE_HANDLE + "} was empty when trying to fetch it from blobstore.")
                .routeId("otp2-netex-export-fetch-latest-for-provider");


        from("direct:otp2FetchStopsNetexExport")
                .log(LoggingLevel.DEBUG, getClass().getName(), correlation() + "Fetching " + stopPlaceExportBlobPath)
                .setProperty("fileName", body())
                .setHeader(FILE_HANDLE, simple(stopPlaceExportBlobPath))
                .to("direct:getBlob")
                .choice()
                .when(body().isNotEqualTo(null))
                .process(e -> e.setProperty(PROP_STOPS_ARCHIVE, e.getIn().getBody(byte[].class)))
                .otherwise()
                .log(LoggingLevel.WARN, getClass().getName(), correlation() + "No stop place export found, unable to create merged Netex for Norway")
                .process(e -> JobEvent.systemJobBuilder(e).state(JobEvent.State.FAILED).build()).to("direct:updateStatus")
                .stop()
                .routeId("otp2-netex-export-fetch-latest-for-stops");

        from("direct:otp2FetchFareZonesNetexExport")
                .choice()
                .when(constant(isFareZoneExportEnabled()))
                    .log(LoggingLevel.DEBUG, getClass().getName(), correlation() + "Fetching " + fareZoneExportBlobPath)
                    .setHeader(FILE_HANDLE, constant(fareZoneExportBlobPath))
                    .to("direct:getBlob")
                    .choice()
                    .when(body().isNotEqualTo(null))
                        .process(e -> e.setProperty(PROP_FARE_ZONES_ARCHIVE, e.getIn().getBody(byte[].class)))
                    .otherwise()
                        .log(LoggingLevel.WARN, getClass().getName(), correlation() + "No fare zone export found at " + fareZoneExportBlobPath + ", unable to create merged Netex for Norway")
                        .process(e -> JobEvent.systemJobBuilder(e).state(JobEvent.State.FAILED).build()).to("direct:updateStatus")
                        .stop()
                    .endChoice()
                .end()
                .routeId("otp2-netex-export-fetch-latest-for-fare-zones");

        from("direct:otp2MergeNetex")
                .log(LoggingLevel.DEBUG, getClass().getName(), correlation() + "Merging Netex files for all providers and stop place registry.")
                .to("direct:otp2PackMergedNetex")
                .setHeader(FILE_HANDLE, constant(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath))
                .log(LoggingLevel.INFO, getClass().getName(), correlation() + "Uploading new combined Netex for Norway for OTP to ${header." + FILE_HANDLE + "}")
                .to("direct:uploadBlob")
                .routeId("otp2-netex-export-merge-file");

        // Packing is timed on its own by the Micrometer route policy, separately from the upload.
        from("direct:otp2PackMergedNetex")
                .process(e -> new File(e.getProperty(FOLDER_NAME, String.class) + MERGED_NETEX_SUBFOLDER).mkdirs())
                .process(this::buildAggregatedExport)
                .routeId("otp2-netex-export-pack");

    }

    private void setProviderExportFiles(Exchange e) {
        e.setProperty(PROP_PROVIDER_EXPORT_FILES, getPublishedProviders().stream()
                .map(p -> p.getChouetteInfo().getReferential() + "-" + CURRENT_AGGREGATED_NETEX_FILENAME)
                .toList());
    }

    private void releaseArchives(Exchange e) {
        e.removeProperty(PROP_PROVIDER_ARCHIVES);
        e.removeProperty(PROP_STOPS_ARCHIVE);
        e.removeProperty(PROP_FARE_ZONES_ARCHIVE);
    }

    @SuppressWarnings("unchecked")
    private void recordProviderArchive(Exchange e) {
        Map<String, byte[]> archives = e.getProperty(PROP_PROVIDER_ARCHIVES, Map.class);
        archives.put(e.getProperty("fileName", String.class), e.getIn().getBody(byte[].class));
    }

    /**
     * Build the aggregated export by copying the entries of the per-provider exports and of the stop place export
     * into a single archive, without decompressing them.
     * <p>
     * The entries are already deflated and the aggregated export does not change their content, so inflating them
     * only to deflate them again was by far the dominant cost of this route. The archives are merged in the order of
     * {@code PROP_PROVIDER_EXPORT_FILES}, and the entries of each in physical order, so the aggregated export is
     * reproducible. The stop place export comes last, because its entries used to be copied into the unpacked
     * folder after the provider exports and therefore won over an entry of the same name. The fare zone export, when
 * configured, follows the stop place export.
     */
    private boolean isFareZoneExportEnabled() {
        return fareZoneExportBlobPath != null && !fareZoneExportBlobPath.isBlank();
    }

    private void buildAggregatedExport(Exchange e) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, byte[]> archives = e.getProperty(PROP_PROVIDER_ARCHIVES, Map.class);
        byte[] stops = e.getProperty(PROP_STOPS_ARCHIVE, byte[].class);
        if (stops == null) {
            throw new MardukException("No stop place export available, unable to create merged Netex for Norway");
        }
        @SuppressWarnings("unchecked")
        List<String> fileNames = e.getProperty(PROP_PROVIDER_EXPORT_FILES, List.class);
        Path target = Paths.get(e.getProperty(FOLDER_NAME, String.class) + MERGED_NETEX_SUBFOLDER + "/merged.zip");

        try (RawZipMerger.Plan plan = RawZipMerger.plan().failOnDuplicateEntry(failOnDuplicateEntry)) {
            int archiveCount = 0;
            for (String fileName : fileNames) {
                byte[] archive = archives.get(fileName);
                if (archive != null) {
                    plan.add(RawZipMerger.Source.of(fileName, archive));
                    archiveCount++;
                }
            }
            plan.addRenamed(RawZipMerger.Source.of(stopPlaceExportBlobPath, stops), netexExportStopsFilePrefix, ".xml");
            archiveCount++;
            if (isFareZoneExportEnabled()) {
                byte[] fareZones = e.getProperty(PROP_FARE_ZONES_ARCHIVE, byte[].class);
                if (fareZones == null) {
                    throw new MardukException("No fare zone export available, unable to create merged Netex for Norway");
                }
                plan.addRenamed(RawZipMerger.Source.of(fareZoneExportBlobPath, fareZones), netexExportFareZonesFilePrefix, ".xml");
                archiveCount++;
            }

            RawZipMerger.Result result = plan.writeTo(target);
            log.info("[correlationId={}] Built the combined Netex for Norway from {} archives: {} entries, {} bytes, {} duplicate entry name(s)",
                    e.getIn().getHeader(CORRELATION_ID), archiveCount, result.entriesWritten(),
                    result.bytesWritten(), result.duplicateNames().size());
        }
        e.getIn().setBody(target.toFile());
    }

}
