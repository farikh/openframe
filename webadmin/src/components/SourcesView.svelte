<script lang="ts">
  import { ApiError, type Source } from "../lib/api/client";
  import { errorMessage, errorText } from "../lib/i18n/errors";
  import { t } from "../lib/i18n/i18n.svelte";
  import { isPlainHttp, isShareLink, isWebAddress, MAX_SOURCES, pollLogin } from "../lib/sources";
  import { drafts } from "../lib/drafts.svelte";
  import { LIMITS } from "../lib/limits";
  import { poll } from "../lib/poll";
  import { api } from "../lib/session.svelte";
  import DriveForm from "./DriveForm.svelte";
  import SourceCard from "./SourceCard.svelte";

  let sources = $state<Source[] | null>(null);
  let error = $state<string | null>(null);
  let tab = $state<"share" | "account" | "drive">("share");

  let link = $state("");
  let password = $state("");
  let name = $state("");
  let linkError = $state<string | null>(null);
  let passwordError = $state<string | null>(null);
  let nameError = $state<string | null>(null);
  let shareMessage = $state<string | null>(null);
  let adding = $state(false);

  let serverUrl = $state("");
  let serverError = $state<string | null>(null);
  let login = $state<{ flowId: string; loginUrl: string } | null>(null);
  let loginMessage = $state<string | null>(null);
  let loginDetail = $state<string | null>(null);
  // While a login is being started: one click and a double click start one login (spec web-admin).
  let connecting = $state(false);

  const full = $derived((sources?.length ?? 0) >= MAX_SOURCES);

  function applySources(list: Source[]) {
    sources = list;
    error = null;
    // A draft of a source that is gone goes with it.
    for (const id of [...drafts.sources.keys()])
      if (!list.some((s) => s.id === id)) drafts.sources.delete(id);
  }

  // The status of a running sync and a change on another device show up without a reload, while the tab is visible.
  const sourcesPoll = poll({
    load: (signal) => api.sources(signal),
    apply: applySources,
    onError: (e) => (error = errorText(e)),
    intervalMs: 3000,
  });
  $effect(() => () => sourcesPoll.stop());

  function load() {
    sourcesPoll.refresh();
  }

  // While the user approves in the other tab, ask the frame every two seconds: one question at a time, and an answer
  // that comes after the flow was cancelled or ended is dropped.
  $effect(() => {
    if (!login) return;
    return pollLogin(
      api.pollSourceLogin,
      login.flowId,
      (outcome) => {
        login = null;
        if (outcome.state === "expired") loginMessage = t("sources.loginExpired");
        else if (outcome.state === "failed") {
          loginMessage = t("sources.loginFailed", {
            message: outcome.error.reason ? t(outcome.error.reason) : outcome.error.text,
          });
          loginDetail = outcome.error.detail;
        } else {
          loginMessage = null;
          serverUrl = "";
          void load();
        }
      },
      (e) => {
        login = null;
        loginMessage = errorText(e);
      },
    );
  });

  /** At once, so that it shows its first sync running. */
  function showAdded(added: Source) {
    sources = [...(sources ?? []).filter((s) => s.id !== added.id), added];
  }

  async function addShare(event: SubmitEvent) {
    event.preventDefault();
    linkError = passwordError = nameError = shareMessage = null;
    if (!isShareLink(link)) {
      linkError = t("sources.linkInvalid");
      return;
    }
    adding = true;
    try {
      const added = await api.addShare({
        link: link.trim(),
        ...(password ? { password } : {}),
        ...(name.trim() ? { name: name.trim() } : {}),
      });
      link = password = name = "";
      showAdded(added);
    } catch (e) {
      if (e instanceof ApiError && e.fields["password"]) passwordError = errorMessage(e);
      else if (e instanceof ApiError && e.fields["link"])
        linkError = e.code === "validation_failed" ? t("sources.linkInvalid") : errorMessage(e);
      else if (e instanceof ApiError && e.fields["name"]) nameError = t("settings.invalid");
      else shareMessage = errorText(e);
    } finally {
      adding = false;
    }
  }

  async function connect(event: SubmitEvent) {
    event.preventDefault();
    if (connecting || login) return;
    connecting = true;
    serverError = null;
    loginMessage = null;
    loginDetail = null;
    try {
      const started = await api.startSourceLogin(serverUrl.trim());
      // A second guard after the frame's own: only a web address is opened.
      if (!isWebAddress(started.loginUrl)) {
        loginMessage = t("sources.loginUrlInvalid");
        return;
      }
      login = { flowId: started.flowId, loginUrl: started.loginUrl };
      window.open(started.loginUrl, "_blank", "noopener");
    } catch (e) {
      if (e instanceof ApiError && e.fields["serverUrl"]) serverError = t("sources.serverInvalid");
      else loginMessage = errorText(e);
    } finally {
      connecting = false;
    }
  }
</script>

<h1>{t("nav.sources")}</h1>
<p class="intro">{t("sources.intro")}</p>
{#if error}<p class="error" role="alert">{error}</p>{/if}

{#if sources}
  <div class="list">
    {#each sources as source (source.id)}
      <SourceCard {source} onchanged={() => void load()} />
    {:else}
      <p class="muted">{t("sources.empty")}</p>
    {/each}
  </div>

  <section class="card add" aria-labelledby="add-source">
    <h2 id="add-source">{t("sources.add")}</h2>
    {#if full}
      <!-- No new source fits, but an account that is one can log in again to get new credentials. -->
      <p class="muted" role="status">{t("sources.full")}</p>
    {:else}
      <div class="tabs" role="tablist">
        <button
          type="button"
          role="tab"
          id="tab-share"
          aria-selected={tab === "share"}
          aria-controls="panel-share"
          onclick={() => (tab = "share")}
        >
          {t("sources.tab.share")}
        </button>
        <button
          type="button"
          role="tab"
          id="tab-account"
          aria-selected={tab === "account"}
          aria-controls="panel-account"
          onclick={() => (tab = "account")}
        >
          {t("sources.tab.account")}
        </button>
        <button
          type="button"
          role="tab"
          id="tab-drive"
          aria-selected={tab === "drive"}
          aria-controls="panel-drive"
          onclick={() => (tab = "drive")}
        >
          {t("sources.tab.drive")}
        </button>
      </div>
    {/if}

    {#if !full && tab === "drive"}
      <div id="panel-drive" role="tabpanel" aria-labelledby="tab-drive">
        <DriveForm onadded={showAdded} />
      </div>
    {:else if !full && tab === "share"}
      <div id="panel-share" role="tabpanel" aria-labelledby="tab-share">
        <form onsubmit={addShare} novalidate>
          <div class="field">
            <label for="share-link">{t("sources.link")}</label>
            <input
              id="share-link"
              type="url"
              inputmode="url"
              placeholder="https://cloud.example.org/s/…"
              bind:value={link}
              disabled={adding}
              aria-invalid={!!linkError}
              aria-describedby="share-link-hint"
            />
            <span class="hint" id="share-link-hint">{t("sources.linkHint")}</span>
            {#if isPlainHttp(link)}<span class="hint warn" role="status">
                {t("sources.httpWarning")}
              </span>{/if}
            {#if linkError}<span class="error" role="alert">{linkError}</span>{/if}
          </div>
          <div class="field">
            <label for="share-password">{t("sources.password")}</label>
            <input
              id="share-password"
              type="password"
              autocomplete="off"
              bind:value={password}
              disabled={adding}
              aria-invalid={!!passwordError}
              aria-describedby="share-password-hint"
            />
            <span class="hint" id="share-password-hint">{t("sources.passwordHint")}</span>
            {#if passwordError}<span class="error" role="alert">{passwordError}</span>{/if}
          </div>
          <div class="field">
            <label for="share-name">{t("sources.shareName")}</label>
            <input
              id="share-name"
              type="text"
              maxlength={LIMITS.sourceName}
              bind:value={name}
              disabled={adding}
              aria-invalid={!!nameError}
            />
            {#if nameError}<span class="error" role="alert">{nameError}</span>{/if}
          </div>
          <div class="actions">
            {#if adding}<span role="status">{t("sources.adding")}</span>{/if}
            <button type="submit" class="primary" disabled={link.trim() === "" || adding}>
              {t("sources.addShare")}
            </button>
          </div>
          {#if shareMessage}<p class="error" role="alert">{shareMessage}</p>{/if}
        </form>
      </div>
    {:else}
      <div
        id="panel-account"
        role={full ? undefined : "tabpanel"}
        aria-labelledby={full ? undefined : "tab-account"}
      >
        <form onsubmit={connect} novalidate>
          <div class="field">
            <label for="nc-server">{t("sources.server")}</label>
            <input
              id="nc-server"
              type="url"
              inputmode="url"
              autocomplete="url"
              placeholder="https://cloud.example.org"
              bind:value={serverUrl}
              disabled={login !== null || connecting}
              aria-invalid={!!serverError}
              aria-describedby="nc-server-hint"
            />
            <span class="hint" id="nc-server-hint">{t("sources.serverHint")}</span>
            {#if isPlainHttp(serverUrl)}<span class="hint warn" role="status">
                {t("sources.httpWarning")}
              </span>{/if}
            {#if serverError}<span class="error" role="alert">{serverError}</span>{/if}
          </div>
          {#if login}
            <p role="status">{t("sources.waiting")}</p>
            <p>
              <a href={login.loginUrl} target="_blank" rel="noopener noreferrer">{t("sources.openLogin")}</a>
              <button type="button" onclick={() => (login = null)}>{t("sources.cancelLogin")}</button>
            </p>
          {:else}
            <div class="actions">
              <button type="submit" class="primary" disabled={serverUrl.trim() === "" || connecting}>
                {t("sources.connect")}
              </button>
            </div>
          {/if}
          {#if loginMessage}
            <p class="error" role="alert">
              {loginMessage}
              {#if loginDetail}<span class="detail">
                  {t("sources.errorDetail", { detail: loginDetail })}
                </span>{/if}
            </p>
          {/if}
        </form>
      </div>
    {/if}
  </section>
{:else if !error}
  <p class="muted">{t("common.loading")}</p>
{/if}

<style>
  .intro {
    max-width: 720px;
  }
  .list,
  .add {
    display: grid;
    gap: 16px;
    max-width: 720px;
  }
  .add {
    margin-top: 16px;
  }
  .add h2 {
    margin: 0;
  }
  .tabs {
    display: flex;
    gap: 4px;
    flex-wrap: wrap;
  }
  .tabs button {
    border-radius: 999px;
  }
  .tabs button[aria-selected="true"] {
    background: var(--accent);
    color: var(--on-accent);
    border-color: var(--accent);
  }
  form {
    display: grid;
    gap: 14px;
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
  .detail {
    display: block;
    font-size: 0.85em;
    opacity: 0.85;
  }
</style>
