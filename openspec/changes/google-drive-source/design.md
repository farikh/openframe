# Design

## Context

The README listed what blocks Google Drive: Google reviews apps that read Drive, and an API key would be shared by all
frames. Google's sign-in for devices with limited input does not offer a scope that reads existing folders.

## Goals / Non-Goals

**Goals:** read a folder without an app registration of the project; no photo lost because Google answered strangely.

**Non-Goals:** signing in with a Google account, Google Photos, writing to Drive, shortcuts to other folders.

## Decisions

### 1. Two ways in, both without credentials of the project

A folder shared by link is read from `embeddedfolderview`, the page Google shows for embedded folders. It needs no key,
but it is not documented. A private folder is read through the Drive API with a service account that the user creates;
the key belongs to the user, so nothing is shared between frames and no review is needed. Rejected: an API key in the
app (one quota for all frames, and a key in a public repository).

### 2. A page that is only half understood is an error

A listing is complete or it fails (`RemoteFolder.list`), because photos that are missing in it are removed. The parser
fails for a page without the list of entries, and for one with more entries than links. For the API, an answer with
`incompleteSearch` fails, and the folder itself is read first, since the API lists a folder that is no longer shared as
an empty one.

### 3. The ID travels in the entity tag

A source knows files by path, Drive by ID. The entity tag in the index is `id:md5:resourcekey`, so an original can be
loaded again after a restart without a listing. For a public folder the MD5 is empty: the page does not name it. A new
version of a file in place is therefore not noticed there. Files of the same path get their ID in the name.

### 4. The original first, Google's JPEG as a fallback

The original keeps the capture date and the position. If the device cannot decode it (HEIC), or Google does not hand it
out, the frame loads Google's JPEG with a width of 1920 pixels. Videos have no fallback.

### 5. Redirects between Google's hosts only

Downloads are redirected to other hosts, which `NextcloudHttp` refuses. `DriveHttp` follows redirects below
`google.com`, `googleapis.com` and `googleusercontent.com`, over `https` only, and drops the `Authorization` header
outside the last two. A redirect to the sign-in page means that the folder is not shared.

### 6. A moved photo is a new photo with the old state

The ID of a photo is made from its path. A move renames the file and replaces the entry in one edit under the library's
lock, as a restore from the trash does, so no scan sees one without the other.

## Risks / Trade-offs

- [Google changes the page] → syncs fail with `protocol`, the photos stay; the private way is not affected.
- [The key on the frame is stolen] → it reads only what is shared with the service account; the user can delete it.
