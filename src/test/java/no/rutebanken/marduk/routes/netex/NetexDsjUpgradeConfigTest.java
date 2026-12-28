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

import org.junit.jupiter.api.Test;

import static no.rutebanken.marduk.routes.netex.NetexDsjUpgradeConfig.originalV115BackupPath;
import static org.assertj.core.api.Assertions.assertThat;

class NetexDsjUpgradeConfigTest {

    @Test
    void theBackupOfAnUploadedDatasetKeepsItsExtension() {
        assertThat(originalV115BackupPath("inbound/received/rb_vyg/netex.zip"))
                .isEqualTo("inbound/received/rb_vyg/netex-original-v115.zip");
    }

    @Test
    void theBackupOfADatasetWithoutExtensionIsJustPostfixed() {
        assertThat(originalV115BackupPath("inbound/received/rb_vyg/netex"))
                .isEqualTo("inbound/received/rb_vyg/netex-original-v115");
    }

    /**
     * A dot in a folder name is not an extension.
     */
    @Test
    void aDotInAFolderNameIsNotMistakenForAnExtension() {
        assertThat(originalV115BackupPath("inbound/received/rb_vyg.v2/netex"))
                .isEqualTo("inbound/received/rb_vyg.v2/netex-original-v115");
    }

    /**
     * Only the last extension is separated, which is what the datasets, always zip archives, need.
     */
    @Test
    void onlyTheLastExtensionIsSeparated() {
        assertThat(originalV115BackupPath("inbound/received/rb_vyg/netex.2026-01-01.zip"))
                .isEqualTo("inbound/received/rb_vyg/netex.2026-01-01-original-v115.zip");
    }
}
