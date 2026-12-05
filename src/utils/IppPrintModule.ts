import { NativeModules } from 'react-native';

/** Result of a successful IPP submission. */
export interface IppPrintResult {
  ok: boolean;
  jobId: number;
}

/** Result of probing a printer's IPP attributes. */
export interface IppProbeResult {
  name: string | null;
  state: string | null;
  /** True when the printer advertises application/pdf in document-format-supported. */
  pdfSupported: boolean;
  /**
   * The document-format the module will actually submit under: 'application/pdf' when the printer
   * advertises it, otherwise 'application/octet-stream' (auto-detect — many printers, e.g. the
   * Brother DCP-T780DW, reject application/pdf by name but accept the same bytes this way).
   */
  willUseFormat: string;
  documentFormatSupported: string[];
}

/**
 * Coded error reasons a print/probe can reject with. Mirrors the native module and the
 * `fk-print-result` bridge contract surfaced to the acomfence page.
 *
 * The page retries `PRINTER_UNREACHABLE` and nothing else, so the split between it and
 * `PRINT_FAILED` is load-bearing rather than cosmetic: the former is only raised before
 * a job is handed to the printer, the latter once one may already be in flight. Widening
 * what may reject with `PRINTER_UNREACHABLE` risks printing a second physical copy.
 */
export type IppErrorCode =
  | 'NO_PRINTER'
  | 'PRINTER_UNREACHABLE'
  | 'PRINT_FAILED'
  | 'IPP_ERROR'
  | 'BAD_PDF';

interface IppPrintModuleType {
  /**
   * Submit a base64-encoded PDF to ipp://address:port/ipp/print. Rejects with an
   * {@link IppErrorCode} as the error `code`.
   */
  printPdf(
    pdfBase64: string,
    address: string,
    port: number,
    copies: number,
  ): Promise<IppPrintResult>;
  /** Query the printer's IPP attributes (document-format-supported, printer-state). */
  probePrinter(address: string, port: number): Promise<IppProbeResult>;
  /** Print a small natively-generated test page. */
  printTestPage(address: string, port: number): Promise<IppPrintResult>;
}

const IppPrintModule: IppPrintModuleType = NativeModules.IppPrintModule;

export default IppPrintModule;
