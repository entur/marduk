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

package no.rutebanken.marduk.routes.chouette;

import no.rutebanken.marduk.Constants;
import no.rutebanken.marduk.MardukRouteBuilderIntegrationTestBase;
import no.rutebanken.marduk.TestConstants;
import org.apache.camel.Exchange;
import org.apache.camel.Produce;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChouetteCopyOriginalDatasetRouteIntegrationTest extends MardukRouteBuilderIntegrationTestBase {

    private static final String LAST_UPDATE_DATE = "2026-09-11T12:03:04.397";

    @Produce("direct:copyOriginalDataset")
    protected ProducerTemplate copyOriginalDataset;

    @Value("${blobstore.gcs.nisaba.exchange.container.name}")
    private String nisabaExchangeContainerName;

    @Value("${chouette.url}")
    private String chouetteUrl;

    @Autowired
    private Map<String, Map<String, byte[]>> blobsInContainers;

    /**
     * The dataset imported by the pipeline is stored once in the Nisaba bucket, under a key built from the last update
     * date known by Chouette.
     */
    @Test
    void copyOriginalDatasetStoresTheDatasetInNisaba() throws Exception {
        AdviceWith.adviceWith(context, "chouette-copy-original-dataset", a -> a.interceptSendToEndpoint(chouetteUrl + "/*")
                .skipSendToOriginalEndpoint()
                .setBody(a.constant(LAST_UPDATE_DATE)));
        context.start();

        byte[] dataset = "original dataset".getBytes(StandardCharsets.UTF_8);
        String fileHandle = "inbound/received/rut/original.zip";
        internalInMemoryBlobStoreRepository.uploadBlob(fileHandle, new ByteArrayInputStream(dataset));

        Map<String, Object> headers = new HashMap<>();
        headers.put(Constants.PROVIDER_ID, TestConstants.PROVIDER_ID_RUT);
        headers.put(Constants.CHOUETTE_REFERENTIAL, TestConstants.CHOUETTE_REFERENTIAL_RUT);
        headers.put(Constants.CORRELATION_ID, "copy-original");
        headers.put(Constants.FILE_HANDLE, fileHandle);
        Exchange result = copyOriginalDataset.send(copyOriginalDataset.getDefaultEndpoint(), e -> e.getIn().setHeaders(headers));

        assertThat(result.getException()).isNull();
        String expectedPath = "imported/rut/rut_2026-09-11T12_03_04.397.zip";
        Map<String, byte[]> nisabaBlobs = blobsInContainers.get(nisabaExchangeContainerName);
        assertThat(nisabaBlobs).containsOnlyKeys(expectedPath);
        assertThat(nisabaBlobs.get(expectedPath)).isEqualTo(dataset);
    }
}
