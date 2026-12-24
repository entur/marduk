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
import no.rutebanken.marduk.exceptions.MardukException;
import no.rutebanken.marduk.TestConstants;
import no.rutebanken.marduk.routes.status.JobEvent;
import org.apache.camel.EndpointInject;
import org.apache.camel.Exchange;
import org.apache.camel.Produce;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static no.rutebanken.marduk.Constants.BLOBSTORE_PATH_OUTBOUND;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.NETEX_1_16_ENTRY;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.mixedArchiveEntries;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.unzip;
import static no.rutebanken.marduk.routes.netex.NetexDsjConverterTest.zip;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertTrue;


class NetexExportMergedRouteIntegrationTest extends MardukRouteBuilderIntegrationTestBase {

    private static final String RB_RUT_EXPORT_PATH = BLOBSTORE_PATH_OUTBOUND + "netex/rb_rut-aggregated-netex.zip";

    @Produce("direct:otp2ExportMergedNetex")
    protected ProducerTemplate startRoute;

    @Value("${netex.export.stop.place.blob.path:tiamat/Full_latest.zip}")
    private String stopPlaceExportBlobPath;

    @Value("${netex.export.file.path:netex/rb_norway-aggregated-netex.zip}")
    private String netexExportMergedFilePath;

    @EndpointInject("mock:updateStatus")
    protected MockEndpoint updateStatus;

    @Test
    void testExportMergedNetex() throws Exception {

        AdviceWith.adviceWith(context, "otp2-netex-export-merged-route", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-report-ok", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));


        // Create stop file in memory blob store
        mardukInMemoryBlobStoreRepository.uploadBlob(stopPlaceExportBlobPath, new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/netex/stops.zip"));

        // Create provider netex export in memory blob store
        mardukInMemoryBlobStoreRepository.uploadBlob(BLOBSTORE_PATH_OUTBOUND + "netex/rb_rut-aggregated-netex.zip", new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/file/beans/netex.zip"));

        updateStatus.expectedMessageCount(2);

        context.start();

        startRoute.requestBody(null);

        updateStatus.assertIsSatisfied();

        List<JobEvent> events = updateStatus.getExchanges().stream().map(e -> JobEvent.fromString(e.getIn().getBody().toString())).toList();
        assertTrue(events.stream().anyMatch(je -> JobEvent.JobDomain.TIMETABLE_PUBLISH.equals(je.getDomain()) && JobEvent.State.STARTED.equals(je.getState())));
        assertTrue(events.stream().anyMatch(je -> JobEvent.JobDomain.TIMETABLE_PUBLISH.equals(je.getDomain()) && JobEvent.State.OK.equals(je.getState())));

        assertThat(mardukInMemoryBlobStoreRepository.getBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath)).as("Expected merged netex file to have been uploaded").isNotNull();
    }


    /**
     * A per-provider export that is not a zip archive (a truncated upload, a blob with the wrong content) must fail
     * the aggregated export and name the offending export: skipping it would publish a Norway dataset silently
     * missing that provider and feed it to the OTP graph build.
     */
    @Test
    void testExportMergedNetexFailsAndNamesACorruptProviderExport() throws Exception {
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-route", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-report-ok", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));

        when(providerRepository.getProviders()).thenReturn(List.of(provider(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT, TestConstants.PROVIDER_ID_RB_RUT, null)));

        mardukInMemoryBlobStoreRepository.uploadBlob(stopPlaceExportBlobPath, new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/netex/stops.zip"));
        byte[] corrupt = "not a zip archive".getBytes(StandardCharsets.UTF_8);
        mardukInMemoryBlobStoreRepository.uploadBlob(RB_RUT_EXPORT_PATH, new ByteArrayInputStream(corrupt));

        context.start();

        assertThatThrownBy(() -> startRoute.requestBody(null))
                .cause()
                .isInstanceOf(MardukException.class)
                .hasMessageContaining(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT + "-aggregated-netex.zip");

        assertThat(mardukInMemoryBlobStoreRepository.getBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath)).as("No aggregated export must be published").isNull();
    }

    /**
     * The aggregated export contains the provider exports of the default folder, unchanged, and the stop place export.
     */
    @Test
    void testExportMergedNetexContainsTheProviderExports() throws Exception {
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-route", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-report-ok", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));

        // the second provider has never published: it is left out without failing the aggregated export
        when(providerRepository.getProviders()).thenReturn(List.of(
                provider(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT, TestConstants.PROVIDER_ID_RB_RUT, null),
                provider("rb_unpublished", 9999L, null)));

        mardukInMemoryBlobStoreRepository.uploadBlob(stopPlaceExportBlobPath, new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/netex/stops.zip"));
        Map<String, byte[]> providerEntries = mixedArchiveEntries();
        mardukInMemoryBlobStoreRepository.uploadBlob(RB_RUT_EXPORT_PATH, new ByteArrayInputStream(zip(providerEntries)));

        updateStatus.expectedMessageCount(2);
        context.start();
        startRoute.requestBody(null);
        updateStatus.assertIsSatisfied();

        Map<String, byte[]> merged = unzip(readBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath));
        assertThat(merged.keySet()).contains("_stops.xml").containsAll(providerEntries.keySet());
        assertThat(merged.get(NETEX_1_16_ENTRY)).isEqualTo(providerEntries.get(NETEX_1_16_ENTRY));
    }

    /**
     * The OTP graph build calls this route and then waits for the build in the same exchange: the downloaded
     * archives must not stay referenced by the exchange once the aggregated export is uploaded.
     */
    @Test
    void testExportMergedNetexReleasesTheDownloadedArchives() throws Exception {
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-route", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));
        AdviceWith.adviceWith(context, "otp2-netex-export-merged-report-ok", a -> a.weaveByToUri("direct:updateStatus").replace().to("mock:updateStatus"));

        when(providerRepository.getProviders()).thenReturn(List.of(provider(TestConstants.CHOUETTE_REFERENTIAL_RB_RUT, TestConstants.PROVIDER_ID_RB_RUT, null)));

        mardukInMemoryBlobStoreRepository.uploadBlob(stopPlaceExportBlobPath, new FileInputStream("src/test/resources/no/rutebanken/marduk/routes/netex/stops.zip"));
        mardukInMemoryBlobStoreRepository.uploadBlob(RB_RUT_EXPORT_PATH, new ByteArrayInputStream(zip(mixedArchiveEntries())));

        context.start();
        Exchange exchange = startRoute.send(e -> { });

        assertThat(exchange.getException()).isNull();
        assertThat(mardukInMemoryBlobStoreRepository.getBlob(BLOBSTORE_PATH_OUTBOUND + netexExportMergedFilePath)).as("Expected merged netex file to have been uploaded").isNotNull();
        assertThat(exchange.getProperties().values())
                .as("No downloaded archive must stay in the exchange properties")
                .noneMatch(NetexExportMergedRouteIntegrationTest::holdsAnArchive);
    }

    private static boolean holdsAnArchive(Object property) {
        return property instanceof byte[]
                || (property instanceof Map<?, ?> map && map.values().stream().anyMatch(byte[].class::isInstance));
    }

    private byte[] readBlob(String path) throws java.io.IOException {
        InputStream blob = mardukInMemoryBlobStoreRepository.getBlob(path);
        assertThat(blob).as("Expected blob %s", path).isNotNull();
        return blob.readAllBytes();
    }
}
