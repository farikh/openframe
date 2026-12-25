<script lang="ts">
  import { ApiError, type Source } from "../lib/api/client";
  import { errorMessage, errorText } from "../lib/i18n/errors";
  import { t } from "../lib/i18n/i18n.svelte";
  import { LIMITS } from "../lib/limits";
  import { api } from "../lib/session.svelte";
  import { isDriveLink } from "../lib/sources";

  interface Props {
    onadded: (source: Source) => void;
  }

  let { onadded }: Props = $props();

  let link = $state("");
  let name = $state("");
  let isPrivate = $state(false);
  let keyFiles = $state<FileList | null>(null);
  let linkError = $state<string | null>(null);
  let keyError = $state<string | null>(null);
  let nameError = $state<string | null>(null);
  let message = $state<string | null>(null);
  let adding = $state(false);

  const keyFile = $derived(isPrivate ? (keyFiles?.[0] ?? null) : null);

  async function add(event: SubmitEvent) {
    event.preventDefault();
    linkError = keyError = nameError = message = null;
    if (!isDriveLink(link)) {
      linkError = t("sources.driveLinkInvalid");
      return;
    }
    if (isPrivate && !keyFile) {
      keyError = t("sources.driveKeyMissing");
      return;
    }
    adding = true;
    try {
      const added = await api.addDriveFolder({
        link: link.trim(),
        ...(keyFile ? { serviceAccountKey: await keyFile.text() } : {}),
        ...(name.trim() ? { name: name.trim() } : {}),
      });
      link = name = "";
      keyFiles = null;
      isPrivate = false;
      onadded(added);
    } catch (e) {
      if (!(e instanceof ApiError)) message = errorText(e);
      else if (e.fields["serviceAccountKey"])
        keyError = e.code === "validation_failed" ? t("sources.driveKeyInvalid") : errorMessage(e);
      else if (e.fields["link"])
        linkError = e.code === "validation_failed" ? t("sources.driveLinkInvalid") : errorMessage(e);
      else if (e.fields["name"]) nameError = t("settings.invalid");
      else message = errorText(e);
    } finally {
      adding = false;
    }
  }
</script>

<form onsubmit={add} novalidate>
  <div class="field">
    <label for="drive-link">{t("sources.driveLink")}</label>
    <input
      id="drive-link"
      type="url"
      inputmode="url"
      placeholder="https://drive.google.com/drive/folders/…"
      bind:value={link}
      disabled={adding}
      aria-invalid={!!linkError}
      aria-describedby="drive-link-hint"
    />
    <span class="hint" id="drive-link-hint">
      {isPrivate ? t("sources.driveLinkHintPrivate") : t("sources.driveLinkHint")}
    </span>
    {#if linkError}<span class="error" role="alert">{linkError}</span>{/if}
  </div>
  <label class="check">
    <input type="checkbox" bind:checked={isPrivate} disabled={adding} />
    <span>{t("sources.drivePrivate")}</span>
  </label>
  {#if isPrivate}
    <div class="field">
      <label for="drive-key">{t("sources.driveKey")}</label>
      <input
        id="drive-key"
        type="file"
        accept=".json,application/json"
        bind:files={keyFiles}
        disabled={adding}
        aria-invalid={!!keyError}
        aria-describedby="drive-key-hint"
      />
      <span class="hint" id="drive-key-hint">{t("sources.driveKeyHint")}</span>
      {#if keyError}<span class="error" role="alert">{keyError}</span>{/if}
    </div>
  {/if}
  <div class="field">
    <label for="drive-name">{t("sources.shareName")}</label>
    <input
      id="drive-name"
      type="text"
      maxlength={LIMITS.sourceName}
      bind:value={name}
      disabled={adding}
      aria-invalid={!!nameError}
    />
    {#if nameError}<span class="error" role="alert">{nameError}</span>{/if}
  </div>
  <div class="actions">
    {#if adding}<span role="status">{t("sources.driveAdding")}</span>{/if}
    <button type="submit" class="primary" disabled={link.trim() === "" || adding}>
      {t("sources.addShare")}
    </button>
  </div>
  {#if message}<p class="error" role="alert">{message}</p>{/if}
</form>

<style>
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
</style>
