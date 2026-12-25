import { expect, test } from "@playwright/test";
import {
  albumTiles,
  driveFile,
  driveFolder,
  foldButton,
  openAllAlbums,
  pairInUi,
  reset,
  usb,
} from "./helpers";

test.beforeEach(async () => {
  await reset();
});

test("A Google Drive folder is a source and its subfolder an album", async ({ page }) => {
  await driveFolder("root-folder-0001", "Familie");
  await driveFolder("folder-beach", "Strand", "root-folder-0001");
  await driveFile("landscape.jpg", "file-000001", "a.jpg", "folder-beach");
  await pairInUi(page);
  await page.getByRole("link", { name: "Quellen" }).click();
  await page.getByRole("tab", { name: "Google Drive" }).click();
  const add = page.getByRole("button", { name: "Hinzufügen" });

  await page.getByLabel("Link des Ordners").fill("https://cloud.example.org/s/abc");
  await add.click();
  await expect(page.getByRole("alert")).toContainText("Ein Link wie https://drive.google.com");
  await page.getByLabel("Link des Ordners").fill("https://drive.google.com/drive/folders/not-shared-0001");
  await add.click();
  await expect(page.getByRole("alert")).toContainText("Der Rahmen kann diesen Ordner nicht öffnen");

  await page.getByLabel("Link des Ordners").fill("https://drive.google.com/drive/folders/root-folder-0001");
  // A private folder needs a key file, and only a real one is taken.
  await page.getByLabel("Ordner privat halten").check();
  await add.click();
  await expect(page.getByRole("alert")).toContainText("Wähle die Schlüsseldatei");
  await page
    .getByLabel("Schlüsseldatei des Dienstkontos")
    .setInputFiles({ name: "key.json", mimeType: "application/json", buffer: Buffer.from("{}") });
  await add.click();
  await expect(page.getByRole("alert")).toContainText("Das ist keine JSON-Schlüsseldatei");
  await page.getByLabel("Ordner privat halten").uncheck();
  await add.click();

  const card = page.getByRole("region", { name: "Familie" });
  await expect(card.getByText("Google-Drive-Ordner")).toBeVisible();
  await expect(card.getByText("1 neu")).toBeVisible();
  await page.getByRole("link", { name: "Fotos" }).click();
  await openAllAlbums(page);
  await expect(albumTiles(page, "Strand")).toHaveCount(1);
});

test("Selected photos move into a new album", async ({ page }) => {
  await usb("landscape.jpg", "alt/a.jpg");
  await usb("landscape.jpg", "alt/b.jpg");
  await pairInUi(page);
  await openAllAlbums(page);
  await page.getByRole("button", { name: "Auswählen" }).click();
  await albumTiles(page, "alt").first().click();
  await page.getByRole("button", { name: "In Album verschieben" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Album", { exact: true }).selectOption({ label: "Neues Album …" });
  await expect(dialog.getByRole("button", { name: "Verschieben" })).toBeDisabled();
  await dialog.getByLabel("Name des neuen Albums").fill("Neu");
  await dialog.getByRole("button", { name: "Verschieben" }).click();
  await expect(foldButton(page, "Neu")).toBeVisible();
  await openAllAlbums(page);
  await expect(albumTiles(page, "Neu")).toHaveCount(1);
  await expect(albumTiles(page, "alt")).toHaveCount(1);
});
