package de.mhus.vance.api.kit;

import de.mhus.vance.api.annotations.GenerateTypeScript;

/**
 * How the {@code value} of an encrypted setting travels inside a kit.
 *
 * <p>Only meaningful for the encrypted setting types ({@code PASSWORD},
 * {@code HIDDEN}) — a plain {@code STRING} has nothing to encode. Declaring
 * it on any other type is refused at parse time rather than ignored: the
 * author who wrote it meant something by it, and silently dropping the line
 * would hide the misunderstanding.
 *
 * <p>Written in {@code settings/<key>.yaml} as {@code encoding:}. Absent
 * means {@link #VAULT}, so every kit written before this field existed keeps
 * its meaning.
 */
@GenerateTypeScript("kit")
public enum KitSecretEncoding {

    /**
     * {@code value} is a vault blob — {@code AesEncryptionService.encryptWith(
     * plaintext, vaultPassword)} — and the install needs the matching vault
     * password to open it.
     *
     * <p>The default, and the only thing a kit that lives <em>at rest</em>
     * somewhere may ship: a git checkout can be cloned by anyone who reaches
     * the repository, and a library archive is a file on a server. The vault
     * password is what keeps the credential out of those copies, and it is
     * shared out of band precisely because the store cannot be trusted with
     * it.
     */
    VAULT,

    /**
     * {@code value} is already encrypted with <b>this deployment's</b> server
     * key, and the install stores it verbatim. No vault password, and no
     * plaintext at any point.
     *
     * <p>Permitted only from {@link KitSourceType#PROJECT}: a tree built out of
     * one project of this deployment for another never comes to rest anywhere a
     * vault password would protect it, and both ends read the same key, so the
     * ciphertext is simply the better wire form.
     *
     * <p>Meaningless anywhere else <em>by construction</em>: a tree carrying
     * these blobs is undecryptable outside the deployment that wrote them. So
     * committing such a tree to git would produce a kit that fails on install
     * elsewhere, and the gate refuses it up front rather than letting it look
     * fine until someone tries.
     *
     * <p>Indistinguishable from {@link #VAULT} by shape —
     * {@code AesEncryptionService.encryptWith} uses the same wire format as
     * {@code encrypt}, only the passphrase differs. That is precisely why this
     * has to be declared rather than detected, and why an unknown
     * {@code encoding:} is refused at parse time instead of surfacing as a
     * decryption failure three frames down.
     */
    SERVER;

    /** What an absent {@code encoding:} line means. */
    public static final KitSecretEncoding DEFAULT = VAULT;
}
