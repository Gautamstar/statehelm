package dev.statehelm.api;

/**
 * Authentication mode for incoming AWS Step Functions RPC requests.
 */
public enum AuthMode {
    /**
     * Skips SigV4 verification for local development and testing.
     */
    DEV_BYPASS,

    /**
     * Enforces AWS Signature Version 4 ({@code AWS4-HMAC-SHA256}) verification.
     */
    SIGV4
}
