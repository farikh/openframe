# Proposal

## Why

Many families keep their photos in Google Drive and have no Nextcloud. Today such photos reach the frame only by upload
or USB. Uploaded photos also stay in the album they were uploaded to: to sort them, they have to be deleted and
uploaded again.

## What Changes

- A Google Drive folder can be a remote source, with its subfolders as albums. The folder is either shared with
  everyone who has the link, or private and shared with a Google service account whose key file the user gives the frame.
- `POST /sources` takes the kind `google-drive` with the link and, for a private folder, `serviceAccountKey`.
- `POST /photos:batch` gets the action `move` with `album`, and the photo overview a button for the selected photos.
- Sync, schedule, status, storage and settings of a source stay as they are and apply to Google Drive as well.

## Capabilities

### New Capabilities

- `google-drive-source`: how a Google Drive folder is added, listed and downloaded.

### Modified Capabilities

- `photo-library`: local photos can be moved to an album.

## Impact

- `:core`: new package `drive`, two kinds of `Connection`, `SourcesRoutes`, `PhotoLibrary`, `LibraryRoutes`.
- Contract and web UI: `SourceKind`, `ShareRequest`, `BatchRequest`; the sources view and the photo overview.
- A `sources.json` with a Google Drive source cannot be read by an older version.
- No new dependency, no change in `:android`.
