<script lang="ts">
  import { untrack } from "svelte";
  import { ApiError, type Source, type SourceKind, type SourceSettings } from "../lib/api/client";
  import { errorText } from "../lib/i18n/errors";
  import { i18n, t, type Key } from "../lib/i18n/i18n.svelte";
  import {
    isPlainHttp,
    isWebAddress,
    pollLogin,
    settingsPatch,
    sourceRanges,
    statusLine,
  } from "../lib/sources";
  import { drafts } from "../lib/drafts.svelte";
  import { LIMITS } from "../lib/limits";
  import { api } from "../lib/session.svelte";
  import ConfirmDialog from "./ConfirmDialog.svelte";

  interface Props {
    source: Source;
    /** The source changed or was removed: the list loads again. */
    onchanged: () => void;
  }

  let { source, onchanged }: Props = $props();

  const kindKeys = {
    "nextcloud-account": "sources.kind.nextcloud-account",
    "nextcloud-share": "sources.kind.nextcloud-share",
    "google-drive": "sources.kind.google-drive",
  } as const satisfies Record<SourceKind, string>;

  // The form and the settings it started from; a change that is not saved yet is a draft, which the next poll does not
  // overwrite and which stays when the user leaves the section (spec web-admin, "Drafts until reload").
  // svelte-ignore state_referenced_locally
  const draft = drafts.sources.get(source.id);
  let base = $state<SourceSettings>(draft?.base ?? current());
  let form = $state<SourceSettings>(draft ? structuredClone(draft.form) : current());
  let errors = $state<Record<string, string>>({});
  let error = $state<string | null>(null);
  let saving = $state(false);
  let saved = $state(false);
  let syncMessage = $state<string | null>(null);
  let confirmRemove = $state(false);
  /**
   * A change the frame refused with `account_login_required` (spec web-admin, "Confirm a wider folder"): the widening
   * fields and the change itself, saved again after a successful confirmation login.
   */
  let widen = $state<{ fields: string[]; patch: Partial<SourceSettings> } | null>(null);
  let confirming = $state<{ flowId: string; loginUrl: string } | null>(null);
  let confirmError = $state<{ text: string; detail: string | null } | null>(null);

  const dirty = $derived(Object.keys(settingsPatch(base, form)).length > 0);
  const needsFolder = $derived(source.kind === "nextcloud-account" && source.settings.folder === "");
  // Open at first for an account that waits for its folder; after that the user decides.
  // A draft keeps them open, so the typed input is in view when the user comes back.
  let settingsOpen = $state(untrack(() => needsFolder || drafts.sources.has(source.id)));
  const status = $derived(statusLine(source.status, i18n.lang));
  const statusText = $derived(
    t(status.key, status.reason ? { ...status.params, reason: t(status.reason) } : status.params),
  );
  const prefix = $derived("src-" + source.id);

  /** The settings as the frame has them, as a plain object that the form can change. */
  function current(): SourceSettings {
    return $state.snapshot(source.settings);
  }

  $effect(() => {
    const next = current();
    untrack(() => {
      if (dirty) return;
      base = next;
      form = structuredClone(next);
    });
  });

  $effect(() => {
    drafts.putSource(source.id, base, form);
  });

  /** Drops the draft and shows the source's settings as the frame has them (spec web-admin, "Discard a draft"). */
  function discard() {
    errors = {};
    widen = null;
    base = current();
    form = current();
  }

  async function save(event: SubmitEvent) {
    event.preventDefault();
    await store(settingsPatch(base, form));
  }

  /** Saves [patch]; a refusal for a wider folder offers the confirmation login instead of an error. */
  async function store(patch: Partial<SourceSettings>) {
    saving = true;
    errors = {};
    error = null;
    widen = null;
    confirmError = null;
    try {
      const next = await api.patchSource(source.id, patch);
      base = next.settings;
      form = structuredClone(next.settings);
      saved = true;
      setTimeout(() => (saved = false), 3000);
      onchanged();
    } catch (e) {
      if (e instanceof ApiError && e.code === "account_login_required")
        widen = { fields: Object.keys(e.fields), patch };
      else if (e instanceof ApiError && Object.keys(e.fields).length > 0) errors = e.fields;
      else error = errorText(e);
    } finally {
      saving = false;
    }
  }

  /** Starts the confirmation login on the source's server and opens its page, as for a new account. */
  async function confirmAccount() {
    if (confirming) return;
    confirmError = null;
    try {
      const started = await api.confirmSourceLogin(source.id);
      // A second guard after the frame's own: only a web address is opened.
      if (!isWebAddress(started.loginUrl)) {
        confirmError = { text: t("sources.loginUrlInvalid"), detail: null };
        return;
      }
      confirming = { flowId: started.flowId, loginUrl: started.loginUrl };
      window.open(started.loginUrl, "_blank", "noopener");
    } catch (e) {
      confirmError = { text: errorText(e), detail: null };
    }
  }

  // Asks the frame about the confirmation login; on success the refused change is saved again, the form stays as it is
  // after a failure.
  $effect(() => {
    if (!confirming) return;
    return pollLogin(
      api.pollSourceLogin,
      confirming.flowId,
      (outcome) => {
        confirming = null;
        if (outcome.state === "done") {
          const patch = widen?.patch;
          if (patch) void store(patch);
        } else if (outcome.state === "expired") {
          confirmError = { text: t("sources.loginExpired"), detail: null };
        } else {
          confirmError = {
            text: t("sources.loginFailed", {
              message: outcome.error.reason ? t(outcome.error.reason) : outcome.error.text,
            }),
            detail: outcome.error.detail,
          };
        }
      },
      (e) => {
        confirming = null;
        confirmError = { text: errorText(e), detail: null };
      },
    );
  });

  async function syncNow() {
    syncMessage = null;
    error = null;
    try {
      const res = await api.syncSource(source.id);
      if (!res.started) syncMessage = t("sources.alreadySyncing");
      onchanged();
    } catch (e) {
      error = errorText(e);
    }
  }

  async function remove() {
    confirmRemove = false;
    try {
      await api.removeSource(source.id);
      drafts.sources.delete(source.id);
      onchanged();
    } catch (e) {
      error = errorText(e);
    }
  }

  function fieldError(key: string): string | undefined {
    if (!errors[key]) return undefined;
    const range = sourceRanges[key];
    return range ? t("settings.range", { min: range[0], max: range[1] }) : t("settings.invalid");
  }
</script>

<section class="card source" aria-labelledby="{prefix}-name">
  <div class="head">
    <h2 id="{prefix}-name">{source.settings.name}</h2>
    <!-- A kind from a newer frame shows as itself. -->
    <span class="muted">
      {(kindKeys as Record<string, Key | undefined>)[source.kind] ? t(kindKeys[source.kind]) : source.kind}
    </span>
  </div>
  <p class="muted">
    {source.user
      ? t("sources.accountOn", { user: source.user, server: source.serverUrl })
      : t("sources.shareOn", { server: source.serverUrl })}
  </p>

  {#if isPlainHttp(source.serverUrl)}<p class="hint warn" role="note">{t("sources.httpWarning")}</p>{/if}
  {#if needsFolder}<p class="hint warn" role="status">{t("sources.noFolder")}</p>{/if}
  {#if status.failed}
    <p class="error" role="alert">
      {statusText}
      {#if status.daily}<span class="detail">{t("sources.rejectedRetry")}</span>{/if}
      {#if status.detail}<span class="detail">
          {t("sources.errorDetail", { detail: status.detail })}
        </span>{/if}
    </p>
  {:else}
    <p role="status" class:muted={source.status.ok === null && !source.status.syncing}>
      {statusText}
    </p>
  {/if}
  {#if syncMessage}<p role="status">{syncMessage}</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}

  <div class="actions">
    <button
      type="button"
      onclick={syncNow}
      disabled={source.status.syncing || source.status.waiting || needsFolder}
    >
      {t("sources.sync")}
    </button>
    <button type="button" class="danger" onclick={() => (confirmRemove = true)}>{t("sources.remove")}</button>
  </div>

  <details bind:open={settingsOpen}>
    <summary>{t("sources.settings")}</summary>
    <form onsubmit={save} novalidate>
      <div class="field">
        <label for="{prefix}-label">{t("sources.name")}</label>
        <input
          id="{prefix}-label"
          type="text"
          maxlength={LIMITS.sourceName}
          bind:value={form.name}
          aria-invalid={!!errors["name"]}
        />
        {#if fieldError("name")}<span class="error" role="alert">{fieldError("name")}</span>{/if}
      </div>
      <label class="check">
        <input type="checkbox" bind:checked={form.enabled} />
        <span>{t("sources.enabled")}</span>
      </label>
      <div class="field">
        <label for="{prefix}-folder">
          {source.kind === "nextcloud-account" ? t("sources.folder") : t("sources.folderShare")}
        </label>
        <input
          id="{prefix}-folder"
          type="text"
          placeholder={t("sources.folderPlaceholder")}
          maxlength={LIMITS.sourceFolder}
          bind:value={form.folder}
          aria-invalid={!!errors["folder"]}
        />
        <span class="hint">
          {source.kind === "nextcloud-account" ? t("sources.folderHint") : t("sources.folderHintShare")}
        </span>
        {#if fieldError("folder")}<span class="error" role="alert">{fieldError("folder")}</span>{/if}
        {#if widen?.fields.includes("folder")}{@render widenNote()}{/if}
      </div>
      <label class="check">
        <input type="checkbox" bind:checked={form.includeSubfolders} />
        <span>{t("sources.includeSubfolders")}</span>
      </label>
      {#if widen && !widen.fields.includes("folder")}{@render widenNote()}{/if}
      <label class="check">
        <input type="checkbox" bind:checked={form.removeVanished} />
        <span>{t("sources.removeVanished")}</span>
      </label>
      <div class="field">
        <label for="{prefix}-interval">{t("sources.interval")}</label>
        <input
          id="{prefix}-interval"
          type="number"
          inputmode="numeric"
          bind:value={form.intervalMinutes}
          aria-invalid={!!errors["intervalMinutes"]}
        />
        {#if fieldError("intervalMinutes")}<span class="error" role="alert">
            {fieldError("intervalMinutes")}
          </span>{/if}
      </div>
      <div class="field">
        <label for="{prefix}-budget">{t("sources.budget")}</label>
        <input
          id="{prefix}-budget"
          type="number"
          inputmode="numeric"
          bind:value={form.originalsBudgetMb}
          aria-invalid={!!errors["originalsBudgetMb"]}
        />
        <span class="hint">{t("sources.budgetHint")}</span>
        {#if fieldError("originalsBudgetMb")}<span class="error" role="alert">
            {fieldError("originalsBudgetMb")}
          </span>{/if}
      </div>
      <div class="actions">
        {#if saved}<span role="status" class="saved">{t("common.saved")}</span>{/if}
        {#if dirty}
          <button type="button" onclick={discard} disabled={saving}>{t("common.discard")}</button>
        {/if}
        <button type="submit" class="primary" disabled={!dirty || saving}>{t("sources.save")}</button>
      </div>
    </form>
  </details>
</section>

{#snippet widenNote()}
  <div class="widen" role="alert">
    <span>{t("sources.widenNote")}</span>
    {#if confirming}
      <span role="status">{t("sources.waiting")}</span>
      <a href={confirming.loginUrl} target="_blank" rel="noopener noreferrer">{t("sources.openLogin")}</a>
    {:else}
      <button type="button" onclick={confirmAccount}>{t("sources.widenConfirm")}</button>
    {/if}
    {#if confirmError}
      <span class="error">
        {confirmError.text}
        {#if confirmError.detail}<span class="detail">
            {t("sources.errorDetail", { detail: confirmError.detail })}
          </span>{/if}
      </span>
    {/if}
  </div>
{/snippet}

{#if confirmRemove}
  <ConfirmDialog
    message={t("sources.confirmRemove", { name: source.settings.name })}
    confirmLabel={t("sources.remove")}
    oncancel={() => (confirmRemove = false)}
    onconfirm={remove}
  />
{/if}

<style>
  .source {
    display: grid;
    gap: 10px;
  }
  .source p {
    margin: 0;
  }
  .head {
    display: flex;
    gap: 12px;
    align-items: baseline;
    flex-wrap: wrap;
  }
  h2 {
    margin: 0;
    overflow-wrap: anywhere;
  }
  details summary {
    cursor: pointer;
    font-weight: 600;
    padding: 4px 0;
  }
  form {
    display: grid;
    gap: 14px;
    margin-top: 10px;
  }
  .actions {
    display: flex;
    gap: 12px;
    justify-content: flex-end;
    align-items: center;
    flex-wrap: wrap;
  }
  .warn {
    color: var(--warning);
  }
  .widen {
    display: grid;
    gap: 6px;
    justify-items: start;
    color: var(--warning);
  }
  .detail {
    display: block;
    font-size: 0.85em;
    opacity: 0.85;
  }
</style>
