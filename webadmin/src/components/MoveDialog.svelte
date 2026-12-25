<script lang="ts">
  import { albumOptions } from "../lib/albums";
  import type { Album } from "../lib/api/client";
  import { t } from "../lib/i18n/i18n.svelte";
  import { LIMITS } from "../lib/limits";

  interface Props {
    albums: Album[];
    /** The album path to move to, empty for no album. */
    onmove: (album: string) => void;
    oncancel: () => void;
  }

  let { albums, onmove, oncancel }: Props = $props();
  let dialog: HTMLDialogElement;

  /** A value no album path can have. */
  const NEW = "/";
  let choice = $state("");
  let newAlbum = $state("");

  const choices = $derived(albumOptions(albums));
  const nameMissing = $derived(choice === NEW && newAlbum.trim() === "");

  $effect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    dialog.showModal();
    return () => {
      if (opener?.isConnected) opener.focus();
    };
  });

  function submit(event: SubmitEvent) {
    event.preventDefault();
    if (!nameMissing) onmove(choice === NEW ? newAlbum.trim() : choice);
  }
</script>

<dialog bind:this={dialog} {oncancel} aria-labelledby="move-title">
  <form onsubmit={submit}>
    <h2 id="move-title">{t("photos.moveTitle")}</h2>
    <div class="field">
      <label for="move-album">{t("upload.album")}</label>
      <select id="move-album" bind:value={choice}>
        <option value="">{t("upload.noAlbum")}</option>
        {#each choices as a (a.value)}<option value={a.value}>{a.label}</option>{/each}
        <option value={NEW}>{t("upload.newAlbum")}</option>
      </select>
    </div>
    {#if choice === NEW}
      <div class="field">
        <label for="move-new-album">{t("upload.newAlbumName")}</label>
        <input id="move-new-album" type="text" maxlength={LIMITS.albumLevel} bind:value={newAlbum} />
      </div>
    {/if}
    <div class="actions">
      <button type="button" onclick={oncancel}>{t("common.cancel")}</button>
      <button type="submit" class="primary" disabled={nameMissing}>{t("photos.move")}</button>
    </div>
  </form>
</dialog>

<style>
  dialog {
    border: 1px solid var(--divider);
    border-radius: var(--radius-m);
    background: var(--surface);
    color: var(--text);
    width: min(440px, calc(100vw - 32px));
    padding: var(--space-5);
  }
  dialog::backdrop {
    background: var(--scrim);
  }
  form {
    display: grid;
    gap: 14px;
  }
  h2 {
    margin: 0;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: var(--space-2);
    flex-wrap: wrap;
  }
</style>
