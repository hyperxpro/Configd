package io.configd.kms.azure;

/**
 * Azure Key Vault or Entra ID communication failure with a message built only from fixed text, the operation, the
 * HTTP status, an allowlisted error code and a GUID-shaped request id. Never carries a cause: azure-core puts the
 * response body into its exception messages, and an echoing endpoint can fill that body with the request. Mapped
 * to KmsUnavailableException so boot fails closed.
 */
final class AzureKeyVaultException extends RuntimeException {

    AzureKeyVaultException(String message) {
        super(message);
    }
}
