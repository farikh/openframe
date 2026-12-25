import type { components } from "./schema";

type S = components["schemas"];
export type Info = S["Info"];
export type Settings = S["Settings"];
export type FramePlace = S["FramePlace"];
export type PlaceResult = S["PlaceResult"];
export type SunTimes = S["SunTimes"];
export type SettingsPatch = S["SettingsPatch"];
export type Photo = S["Photo"];
export type PhotoPatch = S["PhotoPatch"];
export type Crop = S["Crop"];
export type Location = S["Location"];
export type Caption = S["Caption"];
export type Corner = S["Corner"];
export type Presentation = S["Presentation"];
export type FillMode = S["FillMode"];
export type Orientation = S["Orientation"];
export type PhotoPage = S["PhotoPage"];
export type Album = S["Album"];
export type AlbumList = S["AlbumList"];
export type AlbumCounts = S["AlbumCounts"];
export type Client = S["Client"];
export type Invite = S["Invite"];
export type SkippedFile = S["SkippedFile"];
export type TrashEntry = S["TrashEntry"];
export type TrashRestoreResult = S["TrashRestoreResult"];
export type State = S["State"];
export type BatchResult = S["BatchResult"];
export type UploadResult = S["UploadResult"];
export type Source = S["Source"];
export type SourceKind = S["SourceKind"];
export type SourceSettings = S["SourceSettings"];
export type SourceSettingsPatch = S["SourceSettingsPatch"];
export type SourceStatus = S["SourceStatus"];
export type SourceErrorCode = S["SourceErrorCode"];
export type ShareRequest = S["ShareRequest"];
export type SourceLogin = S["SourceLogin"];
export type SourceLoginState = S["SourceLoginState"];
export type DisplayState = S["DisplayState"];
export type UpdateState = S["UpdateState"];
export type UpdateError = S["UpdateError"];
export type InstallRefusal = S["InstallRefusal"];
export type PhotoSort = "date_desc" | "date_asc" | "name_asc" | "name_desc";

/** How long an upload may go without progress before the file is sent, before it counts as a network error. */
export const UPLOAD_STALL_MS = 60_000;

/** How long the frame may take to answer a fully sent file, for example a large HEIC on a slower frame. */
export const UPLOAD_ANSWER_MS = 5 * 60_000;

/**
 * Error response of the API with code and optional errors per field. A frame that cannot be reached, or whose answer
 * cannot be read, is status 0 with the code `network`. [retryAfter] holds the whole seconds of `Retry-After`, if any.
 */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly fields: Record<string, string> = {},
    readonly retryAfter: number | null = null,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

export interface TokenStore {
  get(): string | null;
  set(token: string | null): void;
}

export interface PhotoQuery {
  album?: string;
  /** With `false`, only the photos directly in `album`, not those of its sub-albums. */
  subalbums?: boolean;
  /** With `true`, only the photos that belong to no album; not together with `album`. */
  noalbum?: boolean;
  visible?: boolean;
  sort?: PhotoSort;
  cursor?: string | null;
  limit?: number;
}

export interface ApiOptions {
  tokens: TokenStore;
  /** Called on 401 on a protected route after the token has been discarded. */
  onUnauthorized: () => void;
  base?: string;
  fetch?: typeof fetch;
}

export type Api = ReturnType<typeof createApi>;

export function createApi(options: ApiOptions) {
  const base = options.base ?? "/api/v1";
  const doFetch = options.fetch ?? ((input, init) => fetch(input, init));

  async function call<T>(
    method: string,
    path: string,
    body?: unknown,
    auth = true,
    signal?: AbortSignal,
  ): Promise<T> {
    const headers: Record<string, string> = { Accept: "application/json" };
    const token = options.tokens.get();
    if (auth && token) headers["Authorization"] = `Bearer ${token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    let res: Response;
    let json: unknown;
    try {
      res = await doFetch(base + path, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal,
      });
      if (res.status === 204) return undefined as T;
      const text = await res.text();
      json = text ? JSON.parse(text) : undefined;
    } catch (e) {
      // Network gone, refused, aborted, a body that broke off, or a page that is not the frame's JSON (a proxy's
      // login page): the frame was not reached, whatever the browser's own text says.
      throw unreachable(e);
    }
    if (!res.ok) throw toError(res.status, json, auth, res.headers);
    return json as T;
  }

  function unreachable(cause: unknown): ApiError {
    const e = new ApiError(0, "network", "The frame cannot be reached");
    e.cause = cause;
    return e;
  }

  function toError(status: number, json: unknown, auth: boolean, headers?: Headers): ApiError {
    const error = (json as { error?: { code?: string; message?: string; fields?: Record<string, string> } })
      ?.error;
    if (status === 401 && auth) {
      options.tokens.set(null);
      options.onUnauthorized();
    }
    return new ApiError(
      status,
      error?.code ?? "http_" + status,
      error?.message ?? `HTTP ${status}`,
      error?.fields ?? {},
      retryAfterSeconds(headers?.get("Retry-After") ?? null),
    );
  }

  function query(params: Record<string, string | number | boolean | null | undefined>): string {
    const q = new URLSearchParams();
    for (const [k, v] of Object.entries(params))
      if (v !== undefined && v !== null && v !== "") q.set(k, String(v));
    const s = q.toString();
    return s ? "?" + s : "";
  }

  return {
    info: () => call<Info>("GET", "/info", undefined, false),
    pair: async (code: string, deviceName?: string) => {
      const res = await call<S["PairingResponse"]>(
        "POST",
        "/pairing",
        { code, ...(deviceName ? { deviceName } : {}) },
        false,
      );
      options.tokens.set(res.token);
      return res;
    },
    /** Pairs with the secret from a pairing link (QR code on the frame or invitation). The name comes from the user agent. */
    pairWithSecret: async (secret: string) => {
      const res = await call<S["PairingResponse"]>("POST", "/pairing", { secret }, false);
      options.tokens.set(res.token);
      return res;
    },
    showCodeOnFrame: () => call<void>("POST", "/pairing/code", undefined, false),
    clients: (signal?: AbortSignal) =>
      call<S["ClientList"]>("GET", "/clients", undefined, true, signal).then((r) => r.clients),
    deleteClient: (id: string) => call<void>("DELETE", `/clients/${encodeURIComponent(id)}`),
    renameClient: (id: string, name: string) =>
      call<Client>("PATCH", `/clients/${encodeURIComponent(id)}`, { name }),
    createInvite: () => call<Invite>("POST", "/pairing/invites"),
    settings: () => call<Settings>("GET", "/settings"),
    patchSettings: (patch: SettingsPatch) => call<Settings>("PATCH", "/settings", patch),
    /** A page of the photo list; [signal] aborts it, for example when the overview gives up waiting. */
    photos: (q: PhotoQuery = {}, signal?: AbortSignal) =>
      call<PhotoPage>("GET", "/photos" + query({ ...q }), undefined, true, signal),
    /** Hides or shows a photo, or sets its section (`crop: null` removes it). */
    patchPhoto: (id: string, patch: PhotoPatch) => call<Photo>("PATCH", `/photos/${id}`, patch),
    setPhotoHidden: (id: string, hidden: boolean) => call<Photo>("PATCH", `/photos/${id}`, { hidden }),
    deletePhoto: (id: string) => call<void>("DELETE", `/photos/${id}`),
    batch: (action: "hide" | "show" | "delete", ids: string[]) =>
      call<BatchResult>("POST", "/photos:batch", { action, ids }),
    /** Moves local photos to [album], empty for no album; they get other IDs. */
    movePhotos: (ids: string[], album: string) =>
      call<BatchResult>("POST", "/photos:batch", { action: "move", ids, album }),
    skippedFiles: () => call<S["SkippedFileList"]>("GET", "/skipped-files").then((r) => r.items),
    /** The local photos deleted within the last 7 days, newest first. */
    trash: () => call<S["TrashList"]>("GET", "/trash"),
    restoreTrash: (ids: string[]) => call<TrashRestoreResult>("POST", "/trash:restore", { ids }),
    /** Every album with the counts of its branch, and the counts of the photos without an album. */
    albums: () => call<AlbumList>("GET", "/albums"),
    /** Switches an album with its whole branch; answers with the whole list, since sub-albums change too. */
    setAlbumHidden: (name: string, hidden: boolean) => call<AlbumList>("PATCH", "/albums", { name, hidden }),
    state: (signal?: AbortSignal) => call<State>("GET", "/state", undefined, true, signal),
    exitSafeMode: () => call<Record<string, never>>("POST", "/safe-mode/exit"),
    sources: (signal?: AbortSignal) =>
      call<S["SourceList"]>("GET", "/sources", undefined, true, signal).then((r) => r.sources),
    addShare: (share: Omit<ShareRequest, "kind">) =>
      call<Source>("POST", "/sources", { kind: "nextcloud-share", ...share } satisfies ShareRequest),
    addDriveFolder: (folder: Omit<ShareRequest, "kind" | "password">) =>
      call<Source>("POST", "/sources", { kind: "google-drive", ...folder } satisfies ShareRequest),
    patchSource: (id: string, patch: SourceSettingsPatch) =>
      call<Source>("PATCH", `/sources/${encodeURIComponent(id)}`, patch),
    removeSource: (id: string) => call<void>("DELETE", `/sources/${encodeURIComponent(id)}`),
    syncSource: (id: string) => call<S["SyncRequest"]>("POST", `/sources/${encodeURIComponent(id)}/sync`),
    startSourceLogin: (serverUrl: string) => call<SourceLogin>("POST", "/sources/login", { serverUrl }),
    /** A login that only confirms the account of [sourceId], so that this device may widen its folder. */
    confirmSourceLogin: (sourceId: string) =>
      call<SourceLogin>("POST", "/sources/login", { confirmSourceId: sourceId }),
    pollSourceLogin: (flowId: string) =>
      call<SourceLoginState>("GET", `/sources/login/${encodeURIComponent(flowId)}`),
    display: (signal?: AbortSignal) => call<DisplayState>("GET", "/display", undefined, true, signal),
    /** The frame's places whose name starts with [q], named in the frame's language (spec place-search). */
    places: (q: string, signal?: AbortSignal) =>
      call<S["PlaceList"]>("GET", "/places" + query({ q }), undefined, true, signal).then((r) => r.places),
    /** Switches the display now, until the schedule's next switching time. 409 while not available. */
    setDisplay: (on: boolean) => call<DisplayState>("PUT", "/display", { on }),
    /**
     * Sets the brightness now: stored as the fixed level, or until the dim period ends while the schedule dims.
     * 409 while the frame may not modify system settings.
     */
    setBrightness: (brightness: number) => call<DisplayState>("PUT", "/display", { brightness }),
    /** The update state; [signal] aborts it, for example when the poll gives up waiting. */
    update: (signal?: AbortSignal) => call<UpdateState>("GET", "/update", undefined, true, signal),
    /** Asks for a check now; the answer is the state, also when no check started. */
    checkUpdate: () => call<UpdateState>("POST", "/update/check"),
    /** Opens the installation dialog on the frame. 409 with a code of `InstallRefusal` when refused. */
    installUpdate: () => call<UpdateState>("POST", "/update/install"),

    /**
     * Uploads a file, with progress from 0 to 1. Through XHR, because fetch knows no upload progress (spec web-admin,
     * "Cancel and retry uploads"; design decision 10 of webadmin-robustness):
     * - before the file is fully sent, [signal] cancels it (`upload_cancelled`), and a connection error or 60 s without
     *   progress is `network`; the file can be sent again;
     * - once it is fully sent, the frame stores it even if its answer is lost, so [signal] no longer aborts it, and an
     *   error or no answer within 5 minutes is `upload_unclear`: sending it again could store it twice.
     */
    upload(
      file: File,
      album: string | null,
      onProgress: (fraction: number) => void,
      signal?: AbortSignal,
      /** The file is fully sent: from now on the frame may store it whatever happens to its answer. */
      onSent?: () => void,
    ): Promise<UploadResult> {
      return new Promise((resolve, reject) => {
        const form = new FormData();
        if (album) form.append("album", album);
        form.append("file", file, file.name);
        const xhr = new XMLHttpRequest();
        let sent = false;
        let settled = false;
        let timer: ReturnType<typeof setTimeout> | undefined;
        const finish = (outcome: () => void) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          signal?.removeEventListener("abort", onAbort);
          outcome();
        };
        const fail = (code: "network" | "upload_cancelled" | "upload_unclear", message: string) =>
          finish(() => reject(new ApiError(0, code, message)));
        // Before the file is sent, every progress event starts the stall timer again.
        const watch = () => {
          clearTimeout(timer);
          timer = setTimeout(() => {
            xhr.abort();
            fail("network", "No upload progress for 60 s");
          }, UPLOAD_STALL_MS);
        };
        const onAbort = () => {
          if (sent) return;
          xhr.abort();
          fail("upload_cancelled", "Upload cancelled");
        };
        xhr.open("POST", base + "/photos");
        const token = options.tokens.get();
        if (token) xhr.setRequestHeader("Authorization", `Bearer ${token}`);
        xhr.upload.onprogress = (e) => {
          if (!sent) watch();
          if (e.lengthComputable) onProgress(e.loaded / e.total);
        };
        xhr.upload.onload = () => {
          sent = true;
          onSent?.();
          clearTimeout(timer);
          timer = setTimeout(() => {
            xhr.abort();
            fail("upload_unclear", "Sent, but the frame did not answer");
          }, UPLOAD_ANSWER_MS);
        };
        xhr.onload = () => {
          let json: unknown;
          try {
            json = xhr.responseText ? JSON.parse(xhr.responseText) : undefined;
          } catch {
            json = undefined;
          }
          if (xhr.status === 201) {
            onProgress(1);
            finish(() => resolve(json as UploadResult));
          } else {
            finish(() => reject(toError(xhr.status, json, true)));
          }
        };
        xhr.onerror = () =>
          sent
            ? fail("upload_unclear", "Sent, but the frame did not answer")
            : fail("network", "Network error");
        if (signal?.aborted) {
          fail("upload_cancelled", "Upload cancelled");
          return;
        }
        signal?.addEventListener("abort", onAbort);
        watch();
        xhr.send(form);
      });
    },
  };
}

/** Whether [e] says that the frame could not be reached or its answer not read. */
export function isUnreachable(e: unknown): boolean {
  return e instanceof ApiError && e.code === "network";
}

/** The whole seconds of a `Retry-After` header; the frame never sends the date form. */
function retryAfterSeconds(value: string | null): number | null {
  return value !== null && /^\d+$/.test(value.trim()) ? Number(value.trim()) : null;
}

/** Token in `localStorage`, per browser. Falls back to memory if access fails. */
export function localTokenStore(key = "openframe.token"): TokenStore {
  let memory: string | null = null;
  return {
    get() {
      try {
        return localStorage.getItem(key) ?? memory;
      } catch {
        return memory;
      }
    },
    set(token) {
      memory = token;
      try {
        if (token) localStorage.setItem(key, token);
        else localStorage.removeItem(key);
      } catch {
        // Private mode or similar: memory only.
      }
    },
  };
}
