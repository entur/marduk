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

import no.rutebanken.marduk.Constants;
import org.apache.camel.Header;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

import static no.rutebanken.marduk.Constants.ORIGINAL_NETEX_V115_FILE_NAME_POSTFIX;

/**
 * Configuration of the upgrade of uploaded NeTEx 1.15 datasets to the NeTEx 1.16 DatedServiceJourney structure
 * (see {@link NetexDsjUpgradeRouteBuilder}).
 */
@Component
public class NetexDsjUpgradeConfig {

    @Value("${netex.import.dsj.download.directory:files/netex/dsj}")
    private String downloadDirectory;

    @Value("${netex.import.dsj.xslt.max.file.size.mb:300}")
    private long maxXsltFileSizeMb;

    /**
     * Codespaces whose datasets contain DatedServiceJourneys with replacement information, the only construct that
     * differs between NeTEx 1.15 and NeTEx 1.16. Only their datasets are upgraded; the datasets of the other
     * codespaces are used as is.
     */
    @Value("${netex.dsj.codespaces:VYG,GOA,SJN,FLT}")
    private List<String> dsjCodespaces;

    /**
     * Whether uploaded NeTEx 1.15 datasets are upgraded to NeTEx 1.16.
     */
    @Value("${netex.import.dsj.upgrade.enabled:false}")
    private boolean upgradeEnabled;

    public String getDownloadDirectory() {
        return downloadDirectory;
    }

    public long getMaxXsltFileSizeBytes() {
        return maxXsltFileSizeMb * 1024 * 1024;
    }

    public boolean isUpgradeEnabled() {
        return upgradeEnabled;
    }

    /**
     * Whether the datasets of the given referential (with or without the {@code rb_} prefix) contain
     * DatedServiceJourneys with replacement information and must therefore be upgraded from NeTEx 1.15 to
     * NeTEx 1.16 with the XSLT transformation. The datasets of the other codespaces are used as is.
     */
    public boolean hasDsjReplacements(@Header(Constants.CHOUETTE_REFERENTIAL) String referential) {
        if (referential == null) {
            return false;
        }
        String codespace = referential.toLowerCase(Locale.ROOT);
        if (codespace.startsWith("rb_")) {
            codespace = codespace.substring(3);
        }
        for (String dsjCodespace : dsjCodespaces) {
            if (dsjCodespace.trim().equalsIgnoreCase(codespace)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Path of the copy of a dataset kept as uploaded, before it is overwritten by its NeTEx 1.16 version: the same
     * folder of the same bucket, with the file name postfixed by {@code -original-v115}
     * ({@code inbound/received/rb_vyg/netex.zip} -> {@code inbound/received/rb_vyg/netex-original-v115.zip}).
     * <p>
     * The postfix is inserted before the extension of the file name, if it has one. A dot in a folder name is not
     * an extension, hence the comparison with the position of the last separator.
     */
    public static String originalV115BackupPath(@Header(Constants.FILE_HANDLE) String fileHandle) {
        int lastSeparator = fileHandle.lastIndexOf('/');
        int lastDot = fileHandle.lastIndexOf('.');
        return lastDot > lastSeparator
                ? fileHandle.substring(0, lastDot) + ORIGINAL_NETEX_V115_FILE_NAME_POSTFIX + fileHandle.substring(lastDot)
                : fileHandle + ORIGINAL_NETEX_V115_FILE_NAME_POSTFIX;
    }
}
