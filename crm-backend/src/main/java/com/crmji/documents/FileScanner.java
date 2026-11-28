package com.crmji.documents;

import com.crmji.shared.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Malware-scan hook for uploads. The Essential profile ships the EICAR check only; a ClamAV adapter replaces it in Standard. */
public interface FileScanner {
    void scan(String name, byte[] content);

    @Component
    class Basic implements FileScanner {
        private static final Logger log = LoggerFactory.getLogger(Basic.class);
        private static final String EICAR = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
        @Override public void scan(String name, byte[] content) {
            String head = new String(content, 0, Math.min(content.length, 200), java.nio.charset.StandardCharsets.ISO_8859_1);
            if (head.contains(EICAR)) {
                log.warn("upload rejected by scanner: {}", name);
                throw new ApiException(422, "MALWARE_DETECTED", "The file was rejected by the malware scanner");
            }
        }
    }
}
