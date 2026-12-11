import type { Root } from "hast";

export interface PdfRasterImage {
  readonly dataUrl: string;
  readonly width: number;
  readonly height: number;
}

export interface PdfAssets {
  readonly images: Map<string, PdfRasterImage>;
  readonly diagrams: Map<string, PdfRasterImage>;
  readonly htmlPreviews?: Map<string, readonly PdfRasterImage[]>;
}

export interface PdfWorkerRequest {
  readonly baseUrl: string;
  readonly tree: Root;
  readonly assets: PdfAssets;
  readonly regularFont: ArrayBuffer;
  readonly boldFont: ArrayBuffer;
  readonly italicFont?: ArrayBuffer;
  readonly boldItalicFont?: ArrayBuffer;
  readonly emojiFont?: ArrayBuffer;
  readonly unicodeRegularFont?: ArrayBuffer;
  readonly unicodeBoldFont?: ArrayBuffer;
  readonly unicodeItalicFont?: ArrayBuffer;
  readonly unicodeBoldItalicFont?: ArrayBuffer;
}

export type DocumentExportFormat = "pdf" | "docx";

export type DocumentExportFailurePhase =
  "bootstrap" | "native_error" | "message_decode" | "render_rejection";

export interface DocumentExportWorkerReadyMessage {
  readonly ready: true;
}

export type PdfWorkerResponse =
  | { readonly ok: true; readonly blob: Blob }
  | {
      readonly ok: false;
      readonly failure: "message_decode" | "render_rejection";
    };

export interface PdfFormula {
  readonly svg: string;
  readonly width: number;
  readonly height: number;
}

export type PdfMathRenderer = (source: string, display: boolean) => PdfFormula;

export interface DocxWorkerRequest {
  readonly source: string;
  readonly assets: PdfAssets;
  readonly baseUrl: string;
}

export type DocumentExportRequest =
  | PdfWorkerRequest
  | { readonly kind: "docx"; readonly input: DocxWorkerRequest };
