package com.app.platform.billing.credentials;

/** Lifecycle of one environment's keys (billing.md 4.4). */
public enum CredentialStatus {
    UNSET, UNVERIFIED, VERIFIED, FAILED
}
