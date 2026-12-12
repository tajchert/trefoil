# File downloads

Pinned to T3 Code `46449b5379a0089f4ef3ce85bce10a1d28beb4cb`:
`packages/contracts/src/assets.ts`, mobile `FilePreviewModal.tsx` and
`lib/attachmentDownload.ts`. Adapted contract/parser portions retain T3 MIT attribution.

The authenticated `assets.createUrl` RPC receives `resource`:

- Host paths: `{ "_tag": "media-file", "threadId": "…", "path": "/absolute/file.apk", "disposition": "attachment" }`.
- Structured attachments: `{ "_tag": "attachment", "attachmentId": "…", "fileName": "…", "mimeType": "…", "disposition": "attachment" }` (`mimeType` optional).

Host files can live outside the thread workspace; authorization and file resolution
belong to the T3 server. Trefoil never reads them through a shell or SSH command.
The originating environment/thread must match atomically before issuing the RPC;
cancellation and generation/selection guards also apply before signed HTTP access.

The response supplies `relativeUrl` and numeric epoch-millisecond `expiresAt`.
Only an exact same-origin `/api/assets/{token}/{filename}` URL is accepted, with no
authority, query, fragment or traversal. The shared environment URL/HTTP-consent
policy applies again. The signed GET sends no bearer token or cookies and refuses
redirects. Transfer limit is 512 MiB, timeout 10 minutes; truncated responses fail.

Assistant prose absolute paths, inline file paths and Markdown file destinations
produce cards after streaming ends. Commands, fenced/indented code, directories,
relative paths and ambiguous expressions are omitted. Structured attachment
metadata is preserved for all message roles. Artifact messages stay outside
successful-work folds. Uploads are described in [Uploads](#uploads).

Android streams to a pending MediaStore Downloads/Trefoil item. Failed/cancelled
partials are removed; pending local URIs are journaled for crash cleanup. Completed
files remain on disk. In-app progress/completion state lasts for the ViewModel
lifetime, scoped by environment/thread/reference; after process death the files
remain accessible in the phone's Downloads. A fresh-copy action explicitly fetches
rebuilt artifacts at the same path. Reconnect never resumes or repeats a transfer.

Completed files expose read-granted content-URI Open/Share intents. APK Install
requires Android's per-app unknown-source permission and a separate tap after
returning from Settings, then the normal package installer confirmation. Completion
never opens or installs a file automatically. There is no broad storage permission.

## Uploads

Offered only when the server config has `environment.capabilities.attachmentUploads: true`
(T3 `ServerEnvironmentCapabilities`); otherwise the composer has no attach control and
messages carry `attachments: []` as before. Files (not just images) also need
`fileAttachments.maxUploadBytes`; the client caps it at T3's usual 50 MB and never
claims the larger direct (Tailscale) route, so `fullSizeBytes` is never sent.

1. `attachments.createUploadUrl` over the RPC socket with `{name, mimeType, sizeBytes}`
   for an image (GIF, JPEG, PNG or WebP, at most 10 MB; `type` omitted) or
   `{type: "file", name, mimeType, sizeBytes}` for a file. Names are trimmed, stripped of
   paths and control characters and cut to 255 characters. Limits are checked locally
   first. The result `{attachmentId, relativeUrl, expiresAt}` must have a `ChatAttachmentId`,
   an exact `/api/attachments/upload/{token}` path and a numeric `expiresAt`. Expiry is not
   compared with the device clock, which may be skewed; the server answers an expired slot
   with `404`. A malformed result with a valid `attachmentId` is released.
2. `POST` of the raw bytes to that path on the connection's live route, with
   `Content-Type`, an exact `Content-Length` and no bearer token, DPoP proof, cookie or
   redirect: the signed token in the path is the authorization. The shared environment URL
   and private-LAN HTTP consent policy applies to the base and the resolved target, which
   must stay on the same origin. A source that yields more or fewer bytes than announced
   fails. `204` is success; `404` (slot expired), `413`, `507` and other codes are shown
   as errors.
3. The message references each upload as `{type: "image"|"file", id, name, mimeType,
   sizeBytes}` in `message.dispatch` or `thread.launch` `initialMessage.attachments`
   (at most 100 per message and 80 MB of images, T3 `getProviderAttachmentLimitError`).

An upload is not a thread mutation: a failure leaves the session connected, is never
retried automatically and keeps the draft and its other attachments. A slot whose
transfer failed, or an uploaded attachment the user removes, is released once with
`attachments.delete {attachmentId}`; the server also sweeps expired pending uploads. A
disconnect cancels transfers in flight, and nothing is resumed or repeated after
reconnect. Uploads need a writable session (connected, fresh, `orchestration:operate`).
Bytes, names and tokens are never logged.

Android picks photos with the system Photo Picker and files with the Storage Access
Framework (no storage permission), and takes photos with the camera app through
`ACTION_IMAGE_CAPTURE` into a `FileProvider` cache file (no `CAMERA` permission). Like
T3 mobile, photos are resized by default to a 2000 px longest edge (JPEG quality 85,
PNG stays PNG; other image types such as HEIC are converted to JPEG), which a setting
turns off. Attachments live with the composer draft for the ViewModel lifetime. Picks show
as placeholder chips at once, so a send holds until they are read; an attachment cannot be
removed while a message naming it is in flight. A provider that reports no size is copied
first (stopping past the 10 MB image or 50 MB file cap), and a retry always copies, since
cloud providers can misreport sizes. Local copies and captures are deleted when the pick
leaves the composer; the next start sweeps orphaned copies and day-old captures (a capture
written just before process death returns to the restored composer).
