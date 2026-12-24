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
import no.rutebanken.marduk.routes.status.JobEvent;
import org.apache.camel.EndpointInject;
import org.apache.camel.Produce;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static no.rutebanken.marduk.Constants.DATASET_REFERENTIAL;
import static no.rutebanken.marduk.Constants.VALIDATION_CORRELATION_ID_HEADER;
import static no.rutebanken.marduk.Constants.VALIDATION_DATASET_FILE_HANDLE_HEADER;
import static no.rutebanken.marduk.Constants.VALIDATION_STAGE_EXPORT_NETEX_BLOCKS_POSTVALIDATION;
import static no.rutebanken.marduk.Constants.VALIDATION_STAGE_HEADER;
import static no.rutebanken.marduk.routes.chouette.AntuNetexValidationStatusRouteBuilder.STATUS_VALIDATION_OK;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression guard for the EXPORT_NETEX_BLOCKS_POSTVALIDATION branch of
 * {@code direct:antuNetexValidationComplete}.
 * <p>
 * The branch copies the validated blocks export to its final path and publishes the OK {@link JobEvent}, which must
 * be built after the copy: {@code direct:updateStatus} publishes the body and nothing else (see
 * {@code StatusRouteBuilder}), so a step that replaces the body in between would send an empty message to Nabu.
 * <p>
 * The filtered block is only reachable when post-validation is disabled, hence the dedicated property
 * source: {@code src/test/resources/application.properties} leaves {@code chouette.enablePostValidation}
 * at its {@code true} default.
 */
@TestPropertySource(properties = {"chouette.enablePostValidation=false"})
class AntuNetexBlocksPostValidationStatusRouteBuilderTest extends MardukRouteBuilderIntegrationTestBase {

    private static final String CORRELATION_ID_VALUE = "blocks-postvalidation-regression";

    @Produce("google-pubsub:{{marduk.pubsub.project.id}}:AntuNetexValidationStatusQueue")
    protected ProducerTemplate antuValidationStatusTemplate;

    @EndpointInject("mock:updateStatus")
    protected MockEndpoint updateStatus;

    @Test
    void blocksPostValidationOkCopiesTheBlocksExportAndPublishesTheJobEvent() throws Exception {
        String referential = TestConstants.CHOUETTE_REFERENTIAL_RB_RUT;
        // the file Antu validated, in the internal bucket; the branch copies it to its final path
        String validatedFileHandle = Constants.BLOBSTORE_PATH_NETEX_BLOCKS_EXPORT_BEFORE_VALIDATION
                + referential + "-" + Constants.CURRENT_AGGREGATED_NETEX_FILENAME;
        byte[] sourceArchive = "validated blocks export".getBytes(StandardCharsets.UTF_8);
        internalInMemoryBlobStoreRepository.uploadBlob(validatedFileHandle, new ByteArrayInputStream(sourceArchive));

        AdviceWith.adviceWith(context, "antu-netex-validation-complete", a -> a
                .interceptSendToEndpoint("direct:updateStatus")
                .skipSendToOriginalEndpoint()
                .to("mock:updateStatus"));

        // we must manually start when we are done with all the advice with
        context.start();

        updateStatus.expectedMessageCount(1);

        Map<String, String> headers = new HashMap<>();
        headers.put(VALIDATION_STAGE_HEADER, VALIDATION_STAGE_EXPORT_NETEX_BLOCKS_POSTVALIDATION);
        headers.put(VALIDATION_DATASET_FILE_HANDLE_HEADER, validatedFileHandle);
        headers.put(VALIDATION_CORRELATION_ID_HEADER, CORRELATION_ID_VALUE);
        headers.put(DATASET_REFERENTIAL, referential);
        sendBodyAndHeadersToPubSub(antuValidationStatusTemplate, STATUS_VALIDATION_OK, headers);

        updateStatus.assertIsSatisfied();

        String published = updateStatus.getExchanges().getFirst().getIn().getBody(String.class);
        assertThat(published)
                .as("direct:updateStatus publishes the body and nothing else: the serialised job event must "
                        + "be there")
                .isNotBlank();

        JobEvent jobEvent = JobEvent.fromString(published);
        assertThat(jobEvent.getDomain()).isEqualTo(JobEvent.JobDomain.TIMETABLE);
        assertThat(jobEvent.getAction())
                .isEqualTo(JobEvent.TimetableAction.EXPORT_NETEX_BLOCKS_POSTVALIDATION.name());
        assertThat(jobEvent.getState()).isEqualTo(JobEvent.State.OK);
        assertThat(jobEvent.getCorrelationId()).isEqualTo(CORRELATION_ID_VALUE);
        assertThat(jobEvent.getProviderId()).isEqualTo(TestConstants.PROVIDER_ID_RB_RUT);

        // --- proof that the filtered block really ran ----------------------------------------------
        // the job event is published on both sides of the filter, so without these the test would stay
        // green if chouette.enablePostValidation=false ever stopped reaching the route
        assertThat(internalBlob(Constants.BLOBSTORE_PATH_NETEX_BLOCKS_EXPORT + referential + "-" + Constants.CURRENT_AGGREGATED_NETEX_FILENAME))
                .as("the validated blocks export is copied to its final path")
                .isEqualTo(sourceArchive);
    }

    private byte[] internalBlob(String path) throws IOException {
        InputStream blob = internalInMemoryBlobStoreRepository.getBlob(path);
        assertThat(blob).as("Expected blob %s in the internal bucket", path).isNotNull();
        return blob.readAllBytes();
    }
}
