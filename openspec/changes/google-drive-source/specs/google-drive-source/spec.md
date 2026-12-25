# google-drive-source

## ADDED Requirements

### Requirement: Adding a Google Drive folder
The API SHALL accept the link of a Google Drive folder as a source, with or without the key file of a service account. The frame SHALL read the folder once before it stores anything, and SHALL store nothing if that fails. The key, the ID of the folder and its resource key SHALL never be part of a response or a log line.

#### Scenario: Folder shared by link
- **WHEN** a client adds the link of a folder that is shared with everyone who has the link
- **THEN** the folder is a source of the kind `google-drive` with the name of the folder, and its first sync follows

#### Scenario: Private folder
- **WHEN** a client adds a folder with the key file of a service account it is shared with
- **THEN** the folder is a source, and `user` is the address of the service account

#### Scenario: Folder not shared
- **WHEN** a client adds the link of a folder the frame may not read
- **THEN** the API answers with 400 `drive_not_shared` at `link`, and no source is stored

#### Scenario: Key refused
- **WHEN** Google refuses the key of the service account
- **THEN** the API answers with 400 `drive_key_refused` at `serviceAccountKey`

### Requirement: Listing of a Google Drive folder
A listing SHALL be complete or fail. Subfolders SHALL be albums if the source includes subfolders. Files of the same path SHALL each get a path of their own.

#### Scenario: Page not understood
- **WHEN** Google answers with a page that has no list of entries, or entries without a link
- **THEN** the sync fails with `protocol`, and no photo is removed

#### Scenario: Sharing ended
- **WHEN** the folder is no longer shared with the frame
- **THEN** the sync fails, and the photos stay

#### Scenario: Two files of the same name
- **WHEN** a folder has two files named `same.jpg`
- **THEN** both photos are in the library

### Requirement: Download from Google Drive
The frame SHALL load the original of a file. If the device cannot decode an image, or Google does not hand it out, the frame SHALL load Google's JPEG of it. The access token SHALL only be sent to hosts of Google's API and downloads.

#### Scenario: HEIC on an old device
- **WHEN** the folder has a HEIC photo and the device cannot decode HEIC
- **THEN** the photo is shown from Google's JPEG

#### Scenario: Redirect to another host
- **WHEN** a download is redirected to a host that is not Google's
- **THEN** the download fails, and nothing is sent to that host
