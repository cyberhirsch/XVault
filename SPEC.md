# XVault vault format v1

Shared by the Windows app (`windows/`) and the Android app (`android/`). Each device keeps its own vault; the format is identical, so a vault folder copied between devices opens on either.

## Why public-key wrapping

The inbox watcher must encrypt new files while the vault is **locked** (no password in memory). So every vault has a P-256 key pair:

- the **public key** is stored in plain text and is all the watcher needs to encrypt;
- the **private key** is stored encrypted under the password and is only needed to view.

A thief with the vault folder can add files but cannot read any.

## Layout

```
<vault>/
  vault.json            header, plain JSON
  objects/<id>.xvm      encrypted media blob
  objects/<id>.xvt      encrypted JPEG thumbnail (optional, same id)
  likes.xvi             encrypted blob (kind 3): {"liked":["<id>",…]} (Android)
  hashes.xvi            encrypted blob (kind 3): {"sha256":{"<id>":"<hex of plain content>"}} (duplicate check, Windows and Android; filled lazily)
```

`<id>` = 16 random bytes, lowercase hex (32 chars). Names, types and dates live only inside the encrypted blobs.

## vault.json

```json
{
  "format": "xvault", "version": 1,
  "kdf": "pbkdf2-sha256", "iterations": 600000, "salt": "<b64, 16 bytes>",
  "publicKey": "<b64, 65-byte uncompressed P-256 point 04||X||Y>",
  "privateKey": { "nonce": "<b64, 12 bytes>", "data": "<b64, AES-GCM(PKCS#8 private key) incl. 16-byte tag>" }
}
```

- `KEK = PBKDF2-HMAC-SHA256(UTF-8(password), salt, iterations, 32)`
- `privateKey.data = AES-256-GCM(KEK, nonce, PKCS#8, aad = "XVault-privkey-v1")`
- A failed tag means a wrong password. Changing the password re-encrypts only this field.

## Blob (.xvm / .xvt)

All integers little-endian unless noted.

| off | size | field |
|---|---|---|
| 0 | 4 | magic `XVB1` |
| 4 | 1 | version = 1 |
| 5 | 1 | kind: 1 media, 2 thumbnail, 3 index (likes) |
| 6 | 2 | reserved = 0 |
| 8 | 4 | chunkSize (plaintext bytes per chunk, 1 MiB) |
| 12 | 8 | plaintextLength |
| 20 | 8 | noncePrefix (random) |
| 28 | 2 | ephLen = 65 |
| 30 | 65 | ephemeral P-256 public key, uncompressed |
| … | 12 | wrapNonce |
| … | 48 | wrappedKey = AES-GCM(wrapKey, wrapNonce, fileKey, aad = "XVault-filekey-v1") |
| … | 4 | metaLen |
| … | metaLen | meta = AES-GCM(fileKey, noncePrefix‖FFFFFFFF, UTF-8 JSON, aad = "XVault-meta-v1") |
| H | … | chunks |

Key wrapping (ECIES):

- `shared = ECDH(ephemeralPriv, vaultPub)` — the 32-byte X coordinate
- `wrapKey = HKDF-SHA256(ikm = shared, salt = ephPub ‖ vaultPub, info = "XVault wrap v1", 32)`
- `fileKey` = 32 random bytes, one per blob

Chunks: chunk `i` covers plaintext `[i·chunkSize, min((i+1)·chunkSize, length))` and is stored as
`AES-256-GCM(fileKey, nonce = noncePrefix ‖ BE32(i), aad = SHA-256(header bytes 0..H))`, ciphertext followed by its 16-byte tag.
Chunk `i` starts at `H + i·(chunkSize + 16)`. Because the header (with the length) is bound into every chunk's AAD and the reader expects exactly `ceil(length / chunkSize)` chunks, reordering, truncation and header edits all fail authentication. Random access needs only the chunk that holds the offset, which is what makes encrypted video seekable.

Meta JSON (media): `{"name","mime","type":"image|video|audio|document|note","size","added","modified"}`. Notes are UTF-8 text blobs written in the app; editing a note rewrites its blob under the same id — dates ISO-8601 UTC. Thumbnail meta: `{"of":"<id>"}`.

## Ingest (both apps)

1. A file appears in the inbox (subfolders included). Hidden, temp and partial files (`.tmp .part .crdownload .partial ~$*`) are skipped; non-media extensions are left in place.
2. It must be stable: same size and mtime across two checks, and openable exclusively (Windows).
3. Encrypt to `objects/<id>.xvm.tmp`, flush, verify by decrypting with the in-memory file key and comparing SHA-256 to the source, then rename to `.xvm`. Thumbnail best effort to `.xvt`.
4. Only then delete the original, and any subfolder the ingest left empty.
