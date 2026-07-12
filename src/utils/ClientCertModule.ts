import { NativeModules } from 'react-native';

/**
 * Status of the stored mTLS client certificate, as reported by the native module.
 */
export interface ClientCertStatus {
  /** A certificate is imported and stored. */
  hasCert: boolean;
  /** The stored certificate is enabled for the WebView handshake. */
  enabled: boolean;
  /** Subject DN of the leaf certificate, or null when none. */
  subject: string | null;
  /** Issuer DN of the leaf certificate, or null when none. */
  issuer: string | null;
  /** Expiry (notAfter) as epoch milliseconds; 0 when unknown. */
  notAfter: number;
}

interface ClientCertModuleType {
  /**
   * Open a document picker for a .p12/.pfx file and import it with the given password.
   * Rejects with a friendly message when the password is wrong, the bundle is malformed,
   * or the operator cancels.
   */
  pickAndImportP12(password: string): Promise<ClientCertStatus>;
  /**
   * Import + validate a base64-encoded PKCS#12 (.p12) bundle directly (tests / programmatic).
   * @param p12Base64 base64-encoded .p12 bytes
   * @param password  the .p12 password
   */
  importP12(p12Base64: string, password: string): Promise<ClientCertStatus>;
  getStatus(): Promise<ClientCertStatus>;
  setEnabled(enabled: boolean): Promise<ClientCertStatus>;
  clearClientCert(): Promise<boolean>;
}

const ClientCertModule: ClientCertModuleType = NativeModules.ClientCertModule;

export default ClientCertModule;
