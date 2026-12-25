# Tasks

## 1. Google Drive as a source

- [x] 1.1 Package `drive`: link, page parser, HTTP with Google's redirects, service account tokens, both folders.
  Verify: `DriveFolderTest`.
- [x] 1.2 Connections, kind, connector, `POST /sources`, contract. Verify: `DriveSourceApiTest`.
- [x] 1.3 Tab "Google Drive" in the sources view, texts in English and German. Verify: `drive.spec.ts`.
- [ ] 1.4 Read a real public folder and a real private folder on a frame.

## 2. Move photos

- [x] 2.1 `PhotoLibrary.moveToAlbum`, batch action `move`, contract. Verify: `MoveToAlbumTest`.
- [x] 2.2 Button and dialog in the photo overview. Verify: `drive.spec.ts`.

## 3. Documentation

- [x] 3.1 README: both ways to give access, and what a public folder cannot do.
