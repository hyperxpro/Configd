package io.configd.kms.aws;

/**
 * AWS KMS communication failure with a message built only from fixed text, the API name, the HTTP status and an
 * allowlisted error code. Never carries a cause: SDK exceptions quote service and transport text, which an
 * echoing endpoint can fill with the request. Mapped to KmsUnavailableException so boot fails closed.
 */
final class AwsKmsException extends RuntimeException {

    AwsKmsException(String message) {
        super(message);
    }
}
