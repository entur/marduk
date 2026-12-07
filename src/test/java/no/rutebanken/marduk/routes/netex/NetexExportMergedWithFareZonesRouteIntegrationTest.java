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

package no.rutebanken.marduk.routes.netex;

import no.rutebanken.marduk.MardukRouteBuilderIntegrationTestBase;
import no.rutebanken.marduk.TestConstants;
import no.rutebanken.marduk.routes.status.JobEvent;
import org.apache.camel.EndpointInject;
import org.apache.camel.Produce;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static no.rutebanken.marduk.Constants.BLOBSTORE_PATH_OUTBOUND;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.mixedArchiveEntries;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.unzip;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.zip;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@TestPropertySource(properties = "netex.export.fare.zone.blob.path=" + NetexExportMergedWithFareZonesRouteIntegrationTest.FARE_ZONE_EXPORT_BLOB_PATH)
class NetexExportMergedWithFareZonesRouteIntegrationTest extends MardukRouteBuilderIntegrationTestBase {

    static final String FARE_ZONE_EXPORT_BLOB_PATH = "farezones/Current_latest.zip";
    private static final String MERGED_FILE_NAME = "rb_norway-aggregated-netex.zip";
    private static final byte[] FARE_ZONES_XML = "<PublicationDelivery/>".getBytes(StandardCharsets.UTF_8);

    @Produce("direct:otp2ExportMergedNetex")
    protected ProducerTemplate startRoute;

    @Value("${netex.export.stop.place.blob.path:tiamat/Full_latest.zip}")
    private String stopPlaceExportBlobPath;

    @Value("${netex.export.file.path:netex/rb_norway-aggregated-netex.zip}")
    private String netexExportMergedFilePath;

    @EndpointInject("mock:updateStatus")
    protected MockEndpoint updateStatus;

    @Autowired
    private NetexDsjExportConfig netexDsjExportConfig;

    @BeforeEach
    void setUpProviderAndStops() throws Exception {
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-route", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-report-ok", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-fetch-latest-for-fare-zones", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));

        when(providerRepository.getProviders()).thenReturn(List.of(provider(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT, TestConstants.PROVIDER_ID_RB_RUT, null)));

        mardukInMemoryBlobStoreRepository.uploadBlob(stopPlaceExportBlobPath, new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/netex/stops.zip"));
        byte[] providerExport = zip(mixedArchiveEntries());
        mardukInMemoryBlobStoreRepository.uploadBlob(netexDsjExportConfig.newExportPath(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT), new ByteArrayInputStream(providerExport));
        mardukInMemoryBlobStoreRepository.uploadBlob(netexDsjExportConfig.legacyExportPath(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT), new ByteArrayInputStream(providerExport));
    }

    @Test
    void testExportMergedNetexIncludesFareZones() throws Exception {
        mardukInMemoryBlobStoreRepository.uploadBlob(FARE_ZONE_EXPORT_BLOB_PATH, new ByteArrayInputStream(zip(Map.of("all-farezones.xml", FARE_ZONES_XML))));

        updateStatus.expectedMessageCount(2);
        context.start();
        startRoute.requestBody(null);
        updateStatus.assertIsSatisfied();

        Map<String, byte[]> newMerged = unzip(readBlob(netexDsjExportConfig.variantPath(NetexDsjExportConfig.Variant.NEW, MERGED_FILE_NAME)));
        Map<String, byte[]> legacyMerged = unzip(readBlob(netexDsjExportConfig.variantPath(NetexDsjExportConfig.Variant.LEGACY, MERGED_FILE_NAME)));
        Map<String, byte[]> defaultMerged = unzip(readBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath));

        for (Map<String, byte[]> merged : List.of(newMerged, legacyMerged, defaultMerged)) {
            assertThat(merged.keySet()).contains("_stops.xml", "_farezones.xml").doesNotContain("all-farezones.xml");
            assertThat(merged.get("_farezones.xml")).isEqualTo(FARE_ZONES_XML);
        }
    }

    /**
     * Once the stop place export no longer contains the fare zones, an aggregated export without the fare zone
     * export would feed an OTP graph without fare zones: the export is failed instead.
     */
    @Test
    void testExportMergedNetexFailsWhenFareZoneExportIsMissing() throws Exception {
        updateStatus.expectedMessageCount(2);
        context.start();
        startRoute.requestBody(null);
        updateStatus.assertIsSatisfied();

        List<JobEvent> events = updateStatus.getExchanges().stream().map(e -> JobEvent.fromString(e.getIn().getBody().toString())).toList();
        assertThat(events).extracting(JobEvent::getState).containsExactly(JobEvent.State.STARTED, JobEvent.State.FAILED);
        assertThat(mardukInMemoryBlobStoreRepository.getBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath)).as("No aggregated export must be published").isNull();
    }

    private byte[] readBlob(String path) throws java.io.IOException {
        InputStream blob = mardukInMemoryBlobStoreRepository.getBlob(path);
        assertThat(blob).as("Expected blob %s", path).isNotNull();
        return blob.readAllBytes();
    }
}
