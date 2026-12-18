/* tslint:disable */
/* eslint-disable */
/**
 * The `ReadableStreamType` enum.
 *
 * *This API requires the following crate features to be activated: `ReadableStreamType`*
 */

export type ReadableStreamType = "bytes";

export class IntoUnderlyingByteSource {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    cancel(): void;
    pull(controller: ReadableByteStreamController): Promise<any>;
    start(controller: ReadableByteStreamController): void;
    readonly autoAllocateChunkSize: number;
    readonly type: ReadableStreamType;
}

export class IntoUnderlyingSink {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    abort(reason: any): Promise<any>;
    close(): Promise<any>;
    write(chunk: any): Promise<any>;
}

export class IntoUnderlyingSource {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    cancel(): void;
    pull(controller: ReadableStreamDefaultController): Promise<any>;
}

/**
 * A native QUIC bidirectional stream opened on a [`WasmIrohConnection`].
 */
export class WasmIrohBiStream {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    /**
     * Half-closes the write side of the QUIC stream (FIN).
     */
    finishWrite(): Promise<void>;
    /**
     * Reads up to `max_bytes` from the QUIC stream. Returns `undefined` on clean EOF.
     */
    readChunk(max_bytes: number): Promise<Uint8Array | undefined>;
    /**
     * Abruptly resets both directions of the QUIC stream.
     */
    reset(code: number): Promise<void>;
    /**
     * Writes `chunk` bytes to the QUIC stream.
     */
    writeBytes(chunk: Uint8Array): Promise<void>;
}

/**
 * An active end-to-end encrypted `iroh` QUIC connection in the browser.
 */
export class WasmIrohConnection {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    /**
     * Closes the QUIC connection and tears down the ephemeral browser `iroh::Endpoint`.
     */
    close(reason: string): Promise<void>;
    /**
     * Read the selected path afresh, including after relay changes.
     */
    networkStats(): WasmNetworkStats;
    /**
     * Opens a new native QUIC bidirectional stream.
     */
    openBiStream(): Promise<WasmIrohBiStream>;
    /**
     * Returns the authenticated peer `EndpointId` (64-char lowercase hex).
     */
    remoteEndpointId(): string;
    /**
     * Sends an unreliable QUIC datagram over the connection.
     */
    sendDatagram(payload: Uint8Array): void;
    /**
     * Resolves with a reason string once the QUIC connection closes.
     */
    waitClosed(): Promise<string>;
}

/**
 * A point-in-time view. Never export credentials, full URLs or direct peer IPs.
 */
export class WasmNetworkStats {
    private constructor();
    free(): void;
    [Symbol.dispose](): void;
    readonly direct: boolean;
    readonly homeRelay: string | undefined;
    readonly pathRelay: string | undefined;
    readonly rttMs: number | undefined;
}

/**
 * Dials a target Okou node over pure-browser `iroh` QUIC using ONLY validated
 * Okou `iroh-relay` URLs (zero n0 public relays, zero PKARR/DHT).
 *
 * When `relay_auth_token` is provided, attaches it via upstream `iroh`'s native
 * `RelayMap::with_auth_token` (`?token=<token>` on browser WebSocket upgrade).
 */
export function connectIrohTunnel(endpoint_id_hex: string, relay_urls: string[], relay_auth_token?: string | null): Promise<WasmIrohConnection>;

export type InitInput = RequestInfo | URL | Response | BufferSource | WebAssembly.Module;

export interface InitOutput {
    readonly memory: WebAssembly.Memory;
    readonly __wbg_get_wasmnetworkstats_direct: (a: number) => number;
    readonly __wbg_get_wasmnetworkstats_homeRelay: (a: number, b: number) => void;
    readonly __wbg_get_wasmnetworkstats_pathRelay: (a: number, b: number) => void;
    readonly __wbg_get_wasmnetworkstats_rttMs: (a: number, b: number) => void;
    readonly __wbg_intounderlyingbytesource_free: (a: number, b: number) => void;
    readonly __wbg_intounderlyingsink_free: (a: number, b: number) => void;
    readonly __wbg_intounderlyingsource_free: (a: number, b: number) => void;
    readonly __wbg_wasmirohbistream_free: (a: number, b: number) => void;
    readonly __wbg_wasmirohconnection_free: (a: number, b: number) => void;
    readonly __wbg_wasmnetworkstats_free: (a: number, b: number) => void;
    readonly connectIrohTunnel: (a: number, b: number, c: number, d: number, e: number, f: number) => any;
    readonly intounderlyingbytesource_autoAllocateChunkSize: (a: number) => number;
    readonly intounderlyingbytesource_cancel: (a: number) => void;
    readonly intounderlyingbytesource_pull: (a: number, b: any) => any;
    readonly intounderlyingbytesource_start: (a: number, b: any) => void;
    readonly intounderlyingbytesource_type: (a: number) => number;
    readonly intounderlyingsink_abort: (a: number, b: any) => any;
    readonly intounderlyingsink_close: (a: number) => any;
    readonly intounderlyingsink_write: (a: number, b: any) => any;
    readonly intounderlyingsource_cancel: (a: number) => void;
    readonly intounderlyingsource_pull: (a: number, b: any) => any;
    readonly wasmirohbistream_finishWrite: (a: number) => any;
    readonly wasmirohbistream_readChunk: (a: number, b: number) => any;
    readonly wasmirohbistream_reset: (a: number, b: number) => any;
    readonly wasmirohbistream_writeBytes: (a: number, b: any) => any;
    readonly wasmirohconnection_close: (a: number, b: number, c: number) => any;
    readonly wasmirohconnection_networkStats: (a: number) => number;
    readonly wasmirohconnection_openBiStream: (a: number) => any;
    readonly wasmirohconnection_remoteEndpointId: (a: number, b: number) => void;
    readonly wasmirohconnection_sendDatagram: (a: number, b: number, c: any) => void;
    readonly wasmirohconnection_waitClosed: (a: number) => any;
    readonly ring_core_0_17_14__bn_mul_mont: (a: number, b: number, c: number, d: number, e: number, f: number) => void;
    readonly __wasm_bindgen_func_elem_12975: (a: number, b: number, c: number, d: any) => void;
    readonly __wasm_bindgen_func_elem_12977: (a: number, b: number, c: any, d: any) => void;
    readonly __wasm_bindgen_func_elem_2292: (a: number, b: number, c: any) => void;
    readonly __wasm_bindgen_func_elem_4712: (a: number, b: number, c: any) => void;
    readonly __wasm_bindgen_func_elem_5812: (a: number, b: number, c: any) => void;
    readonly __wasm_bindgen_func_elem_12818: (a: number, b: number) => void;
    readonly __wasm_bindgen_func_elem_4492: (a: number, b: number) => void;
    readonly __wasm_bindgen_func_elem_4985: (a: number, b: number) => void;
    readonly __wasm_bindgen_func_elem_5059: (a: number, b: number) => void;
    readonly __wbindgen_export: (a: number, b: number) => number;
    readonly __wbindgen_export2: (a: number, b: number, c: number, d: number) => number;
    readonly __wbindgen_export3: (a: number, b: number, c: number) => void;
    readonly __wbindgen_export4: (a: number) => void;
    readonly __wbindgen_export5: () => number;
    readonly __wbindgen_externrefs: WebAssembly.Table;
    readonly __wbindgen_export6: (a: number, b: number) => void;
    readonly __wbindgen_export7: (a: number, b: number) => void;
    readonly __wbindgen_add_to_stack_pointer: (a: number) => number;
    readonly __wbindgen_export8: (a: number) => void;
    readonly __wbindgen_start: () => void;
}

export type SyncInitInput = BufferSource | WebAssembly.Module;

/**
 * Instantiates the given `module`, which can either be bytes or
 * a precompiled `WebAssembly.Module`.
 *
 * @param {{ module: SyncInitInput }} module - Passing `SyncInitInput` directly is deprecated.
 *
 * @returns {InitOutput}
 */
export function initSync(module: { module: SyncInitInput } | SyncInitInput): InitOutput;

/**
 * If `module_or_path` is {RequestInfo} or {URL}, makes a request and
 * for everything else, calls `WebAssembly.instantiate` directly.
 *
 * @param {{ module_or_path: InitInput | Promise<InitInput> }} module_or_path - Passing `InitInput` directly is deprecated.
 *
 * @returns {Promise<InitOutput>}
 */
export default function __wbg_init (module_or_path: { module_or_path: InitInput | Promise<InitInput> } | InitInput | Promise<InitInput>): Promise<InitOutput>;
