package com.eric.governanceApi.governanceApi.shared.event;

// An entity whose access-relevant fields (name, chip, firmware) feed the access projection
public interface AccessFingerprinted {

    String accessFingerprint();

    void rememberAccessFingerprint();

    boolean accessFingerprintChanged();
}
