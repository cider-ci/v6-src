(ns cider-ci.utils.ssh-sig
  "SSH commit signatures (`git -c gpg.format=ssh`, the sshsig format of
   OpenSSH's `ssh-keygen -Y`): the armored block in a commit's gpgsig header,
   its parsed contents, and verification against trusted public keys.

   The decision what is trusted is ours (the key embedded in the signature
   must be one of the given keys, namespace `git`, hash sha256 or sha512, no
   SHA-1 RSA); the cryptographic check is OpenSSH's, via `ssh-keygen -Y
   verify` with an allowed-signers file written for the call. Nothing from
   any git or ssh configuration takes part; a non-zero exit, a timeout or
   output that cannot be parsed counts as not verified."
  (:require
    [cider-ci.utils.system :as system]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [taoensso.timbre :refer [debug info warn]])
  (:import
    [java.nio ByteBuffer]
    [java.nio.file Files]
    [java.nio.file.attribute FileAttribute]
    [java.security MessageDigest]
    [java.util Base64]))


;;; the armored block in a commit ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; The gpgsig header: at the start of a line in the commit's header section
;; (everything before the first empty line), its continuation lines indented
;; by one space. Text in the commit message is never taken for a signature.
(def ^:private block-re
  #"(?ms)^gpgsig (-----BEGIN SSH SIGNATURE-----\n(?: [^\n]*\n)*? -----END SSH SIGNATURE-----)\n")

(defn- header-and-body [cat-file-commit]
  (let [[head body] (str/split (or cat-file-commit "") #"\n\n" 2)]
    [(str head "\n") body]))

(defn extract-armored-signature
  "The `-----BEGIN SSH SIGNATURE-----` block of a `git cat-file -p` commit,
   without the gpgsig header's leading spaces, or nil."
  [cat-file-commit]
  (when-let [block (some->> cat-file-commit header-and-body first (re-find block-re) second)]
    (str (->> (str/split block #"\n") (map str/trim) (remove str/blank?) (str/join "\n")) "\n")))

(defn cat-file-commit-wo-signature
  "The commit object without its SSH signature header: what was signed."
  [cat-file-commit]
  (let [[head body] (header-and-body cat-file-commit)
        head (str/replace head block-re "")]
    (if body (str head "\n" body) head)))

(defn ssh-signed? [cat-file-commit]
  (boolean (some->> cat-file-commit header-and-body first (re-find block-re))))


;;; wire format ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- read-string-field ^bytes [^ByteBuffer bb]
  (let [n (.getInt bb)
        a (byte-array n)]
    (.get bb a)
    a))

(defn- utf8 [^bytes a] (String. a "UTF-8"))

(defn- b64-decode ^bytes [^String s] (.decode (Base64/getDecoder) s))

(defn key-fingerprint
  "`SHA256:<base64 without padding>` of a public key blob, as ssh-keygen -l."
  [^bytes blob]
  (str "SHA256:" (.encodeToString (.withoutPadding (Base64/getEncoder))
                                  (.digest (MessageDigest/getInstance "SHA-256") blob))))

(defn parse-public-key
  "A public key line `<type> <base64> [comment]` as {:key_type :blob
   :fingerprint :public_key (type and base64) :comment}, or nil when it is
   not one (the type inside the blob must match the one in front)."
  [line]
  (try
    (let [[t b64 & comment] (-> line str str/trim (str/split #"\s+"))
          blob (b64-decode b64)
          bb   (ByteBuffer/wrap blob)
          inner-type (utf8 (read-string-field bb))]
      (when (and t b64 (= t inner-type) (re-matches #"(sk-)?(ssh|ecdsa)-[a-z0-9@.-]+" t))
        {:key_type    t
         :blob        blob
         :public_key  (str t " " b64)
         :fingerprint (key-fingerprint blob)
         :comment     (some->> comment (str/join " ") not-empty)}))
    (catch Exception _ nil)))

(defn parse-signature
  "The armored sshsig block as {:public_key_blob :key_type :fingerprint
   :namespace :hash_algorithm :sig_algorithm}, or nil when it is not one."
  [armored]
  (try
    (let [b64   (->> (str/split-lines armored)
                     (remove #(str/starts-with? % "-----"))
                     (map str/trim)
                     (str/join ""))
          blob  (b64-decode b64)
          bb    (ByteBuffer/wrap blob)
          magic (byte-array 6)]
      (.get bb magic)
      (when (= "SSHSIG" (utf8 magic))
        (let [_version  (.getInt bb)
              pk        (read-string-field bb)
              ns        (utf8 (read-string-field bb))
              _reserved (read-string-field bb)
              hash-alg  (utf8 (read-string-field bb))
              sig       (read-string-field bb)
              sig-alg   (utf8 (read-string-field (ByteBuffer/wrap sig)))
              key-type  (utf8 (read-string-field (ByteBuffer/wrap pk)))]
          {:public_key_blob pk
           :key_type        key-type
           :fingerprint     (key-fingerprint pk)
           :namespace       ns
           :hash_algorithm  hash-alg
           :sig_algorithm   sig-alg})))
    (catch Exception _ nil)))

(defn commit-signature-info
  "What the commit's SSH signature says by itself (not verified): the
   signing key's fingerprint and type, namespace and algorithms; nil when
   the commit carries no SSH signature."
  [cat-file-commit]
  (some-> cat-file-commit extract-armored-signature parse-signature (dissoc :public_key_blob)))

(defn armored-signature-info
  "As commit-signature-info, for a stored armored block (commits.signature)."
  [armored]
  (some-> armored parse-signature (dissoc :public_key_blob)))

(defn acceptable-signature?
  "The rules before any cryptography: namespace git, sha256 or sha512, and
   no SHA-1 RSA signature."
  [{:keys [namespace hash_algorithm sig_algorithm]}]
  (and (= "git" namespace)
       (contains? #{"sha256" "sha512"} hash_algorithm)
       (not= "ssh-rsa" sig_algorithm)))


;;; ssh-keygen ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn openssh-version
  "[major minor] of the OpenSSH tools, or nil when `ssh -V` is not there."
  []
  (try
    (let [{:keys [out err]} (system/exec! ["ssh" "-V"] {:timeout "10 Seconds"})
          [_ ma mi] (re-find #"OpenSSH_(\d+)\.(\d+)" (str out err))]
      (when ma [(Integer/parseInt ma) (Integer/parseInt mi)]))
    (catch Exception _ nil)))

(def minimum-version [8 1])

(defn ssh-keygen-usable?
  "`ssh-keygen -Y` exists since OpenSSH 8.1 (8.2 for sk-* keys)."
  []
  (when-let [v (openssh-version)]
    (>= (compare v minimum-version) 0)))

(defn- with-temp-dir [f]
  (let [dir (.toFile (Files/createTempDirectory "cider-ci-sshsig" (make-array FileAttribute 0)))]
    (try (f dir)
         (finally (doseq [^java.io.File x (reverse (file-seq dir))] (.delete x))))))

(def ^:private good-re #"Good \"git\" signature for \S+ with \S+ key (SHA256:\S+)")

(defn verify
  "The fingerprint of the trusted key that signed the commit, or nil. keys:
   public key lines (`<type> <base64> [comment]`). The signature's embedded
   key must be one of them; then ssh-keygen verifies the signature over the
   commit without its gpgsig header."
  [cat-file-commit keys]
  (when-let [armored (extract-armored-signature cat-file-commit)]
    (when-let [sig (parse-signature armored)]
      (when (acceptable-signature? sig)
        (when-let [k (some (fn [line]
                             (let [pk (parse-public-key line)]
                               (when (and pk (java.util.Arrays/equals ^bytes (:blob pk)
                                                                      ^bytes (:public_key_blob sig)))
                                 pk)))
                           keys)]
          (with-temp-dir
            (fn [dir]
              (let [allowed (io/file dir "allowed_signers")
                    sigfile (io/file dir "commit.sig")]
                (spit allowed (str "cider-ci namespaces=\"git\" " (:public_key k) "\n"))
                (spit sigfile armored)
                (try
                  (let [{:keys [out]} (system/exec! ["ssh-keygen" "-Y" "verify"
                                                     "-f" (.getPath allowed) "-I" "cider-ci"
                                                     "-n" "git" "-s" (.getPath sigfile)]
                                                    {:in (cat-file-commit-wo-signature cat-file-commit)
                                                     :timeout "30 Seconds"})
                        [_ fp] (re-find good-re (str out))]
                    (when (= fp (:fingerprint k)) fp))
                  (catch Exception e
                    (debug "ssh-keygen did not verify the signature:" (.getMessage e))
                    nil))))))))))
