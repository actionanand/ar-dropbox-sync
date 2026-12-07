# Signing keys and publishing credential recovery

This is a maintainer-only guide. Consumers do not need publishing credentials. Maven Central uses an OpenPGP signature to verify artifact integrity and a separate Portal token to authorize uploads. JitPack builds in this project do not need these secrets.

## Key generation and identity

Install GnuPG on a trusted workstation. In Linux or WSL:

```sh
export GPG_TTY=$(tty)
gpg --list-secret-keys --keyid-format LONG
gpg --full-generate-key
```

Reuse a suitable existing signing key rather than creating another unnecessarily. RSA 4096 with a strong passphrase is a compatible choice. Choose a validity period according to your security policy. Public identity metadata (name, email, comment) can become publicly accessible. Use an appropriate developer identity.

```sh
gpg --list-secret-keys --keyid-format LONG
GPG_KEY="YOUR_FULL_PRIMARY_FINGERPRINT"
gpg --fingerprint "$GPG_KEY"
```

The fingerprint and key ID identify the key; they are not private key material. The public key verifies signatures, and the private key creates them. The revocation certificate can permanently revoke the key. Keep the private key, revocation certificate and passphrases confidential.

## Export and encrypt a backup

In Bash, use a private Linux home directory outside source control. Avoid relying on Unix mode bits on Windows-mounted filesystems. Use a fresh directory for each backup; never overwrite the last working copy before testing.

```bash
(
    set -euo pipefail
    umask 077
    BACKUP_DIR=$(mktemp -d "$HOME/signing-backup.XXXXXX")
    gpg --armor --output "$BACKUP_DIR/signing-private.asc" \
        --export-secret-keys "$GPG_KEY"
    gpg --armor --output "$BACKUP_DIR/signing-public.asc" \
        --export "$GPG_KEY"
    cp "$(gpgconf --list-dirs homedir)/openpgp-revocs.d/$GPG_KEY.rev" \
        "$BACKUP_DIR/signing-revocation.rev"
    for file in signing-private.asc signing-public.asc signing-revocation.rev; do
        test -s "$BACKUP_DIR/$file"
    done
    gpg --show-keys --with-fingerprint "$BACKUP_DIR/signing-public.asc"
    tar -C "$BACKUP_DIR" -czf - . \
        | gpg --symmetric --cipher-algo AES256 \
          --output "$BACKUP_DIR.tar.gz.gpg"
    gpg --decrypt "$BACKUP_DIR.tar.gz.gpg" | tar -tzf -
    printf 'Backup directory: %s\nArchive: %s.tar.gz.gpg\n' "$BACKUP_DIR" "$BACKUP_DIR"
)
```

If the automatic revocation certificate does not exist, create one with gpg --gen-revoke and save it securely before building the archive. The private key export retains its original passphrase protection. The archive passphrase should be different; changing it does not change the signing key or fingerprint.

Keep a verified encrypted archive on an independent backup device or encrypted service. A WSL copy alone is insufficient. Keep passphrases in a separate password manager; storing them with the archive defeats much of its protection. Even private repositories are not end-to-end encrypted secret stores. Keep raw exports only as long as necessary. Deleting a file is not guaranteed secure erasure.

## Verify recovery from the archive

Set ARCHIVE to the actual archive path and GPG_KEY to the expected full fingerprint. Use a fresh temporary GPG home to test without modifying the active keyring. Enter the archive passphrase at decryption, then the original signing passphrase when requested.

```bash
ARCHIVE="/path/to/signing-backup.tar.gz.gpg"
(
    set -euo pipefail
    umask 077
    TEMP_DIR=$(mktemp -d)
    KEYRING="$TEMP_DIR/keyring"
    mkdir -m 700 "$KEYRING"
    trap 'gpgconf --homedir "$KEYRING" --kill gpg-agent || true; rm -rf -- "$TEMP_DIR"' EXIT
    gpg --no-symkey-cache --decrypt "$ARCHIVE" | tar -xzf - -C "$TEMP_DIR"
    gpg --homedir "$KEYRING" --import "$TEMP_DIR/signing-private.asc"
    FINGERPRINT=$(gpg --homedir "$KEYRING" --with-colons --list-secret-keys "$GPG_KEY" \
        | awk -F: '$1=="fpr" && !found {print $10; found=1}')
    test "$FINGERPRINT" = "$GPG_KEY"
    gpgconf --homedir "$KEYRING" --kill gpg-agent
    printf 'Signing recovery test\n' > "$TEMP_DIR/test.txt"
    gpg --homedir "$KEYRING" --local-user "$GPG_KEY" \
        --armor --detach-sign "$TEMP_DIR/test.txt"
    gpg --homedir "$KEYRING" --verify "$TEMP_DIR/test.txt.asc" "$TEMP_DIR/test.txt"
)
```

Only extract trusted archives you created. Expect a good signature and the original fingerprint; an unknown-trust warning is normal in an isolated keyring. Stop if any step fails. Preserve the last verified backup.

## Restore on a new workstation

Install GnuPG, retrieve the encrypted archive, and run the recovery test above first. Extract the archive to a secure temporary directory, then import signing-private.asc into the normal keyring with gpg --import. This restores both the private key and associated public key. Check gpg --list-secret-keys --keyid-format LONG and sign a test message. Never import the revocation certificate during ordinary recovery. Store the certificate securely for emergencies. Do not delete the active GPG home simply to remove redundant exports.

## Distribute the public key

```sh
gpg --keyserver hkps://keyserver.ubuntu.com --send-keys "$GPG_KEY"
```

Verify independent retrieval using a fresh GPG home and compare the full fingerprint:

```bash
(
    set -eu
    TEMP_HOME=$(mktemp -d)
    trap 'gpgconf --homedir "$TEMP_HOME" --kill gpg-agent || true; rm -rf -- "$TEMP_HOME"' EXIT
    gpg --homedir "$TEMP_HOME" --keyserver hkps://keyserver.ubuntu.com --recv-keys "$GPG_KEY"
    gpg --homedir "$TEMP_HOME" --fingerprint "$GPG_KEY"
)
```

Consult the current Central signing requirements if a keyserver fails. Never publish the private key or revocation certificate as ordinary key material.

## GitHub Actions and Portal credentials

Verify namespace ownership in Central Portal and create a publishing token. The generated username and password are separate from the account login and GPG passphrase. The Base64 combination is confidential and unnecessary for this Gradle workflow.

From the public library checkout, using an authenticated GitHub CLI:

```bash
gh auth status
gh secret set MAVEN_CENTRAL_USERNAME
gh secret set MAVEN_CENTRAL_PASSWORD
set -o pipefail
gpg --armor --export-secret-keys "$GPG_KEY" | gh secret set MAVEN_CENTRAL_SIGNING_KEY
gh secret set MAVEN_CENTRAL_SIGNING_PASSWORD
gh secret list
```

Enter token username, token password and the original signing-key passphrase at their respective prompts. Do not put secrets into shell arguments or logs. The workflow uses the maven-central environment; optionally store the four secrets at environment scope using --env maven-central after creating that environment. Restrict access and release approvals where supported. Avoid duplicate secret definitions, as environment secrets can override repository secrets. The secret list confirms names, not correct values.

## Renewal, rotation and compromise

- A new computer does not require a new key; restore the existing backup.
- If a Portal token expires, replace its username and password in Actions and revoke the old token.
- To adjust key expiry, use gpg --edit-key with the full fingerprint, then expire and save. Review subkey expiry separately. Redistribute the updated public key and refresh backups and CI secrets.
- If a key or passphrase is compromised, stop publishing, revoke the affected key, create a replacement, distribute its public key and update CI secrets. Publish the revocation intentionally using the GnuPG certificate instructions; revocation is permanent.
- A lost private key cannot be reconstructed from the public key. Restore the verified backup or replace the key and revoke the old one if possible.
- Key rotation does not require changing Maven coordinates or rewriting existing published versions. Revocation can affect verification of older signatures.

See [Publishing](PUBLISHING.md) for release gates and the [release runbook](RELEASE-RUNBOOK.md) for secret formats and routine deployment commands. Official references: [Central PGP requirements](https://central.sonatype.org/publish/requirements/gpg/), [GnuPG documentation](https://gnupg.org/documentation/manuals/gnupg/), and [GitHub CLI secret set](https://cli.github.com/manual/gh_secret_set).
