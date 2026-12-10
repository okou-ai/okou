# Original-offer audit (app)

A manual, fixed-query financial snapshot for retiring the old advance-offer path.
Run only reviewed `main` through **Original offer audit** with its full
`expected_sha`. The workflow uses the owning repository's existing production
credentials. It does not run migrations, recovery, grants or business processors.

## Local invocation

Requires Python 3, OpenSSL 3 and `psql` (PostgreSQL 17 or later). From the repository root,
provide `DATABASE_URL` and `AUDIT_RECIPIENT_CERT` (an RSA recipient certificate
in PEM format) through the environment, then run:

```sh
python3 ops/original-offer-audit/run.py
```

App additionally accepts `AUDIT_INVOICE_HASHES`, a JSON array of at most 900
unique lowercase SHA-256 hex digests of original invoice IDs collected from the Marketing/Atom reports and Stripe.
Pass the hashes of their union to include payments whose offer projection is missing. All App
offer projections, including tombstones, are always inspected. The report records
the supplied scope; an empty list alone cannot prove external invoice coverage.
Member wallet evidence uses the original offer's canonical `invoice:{invoiceId}`
key; shared organization credit lots are exported separately.

## Output and failure

The operator replaces its owned `original-offer-audit-report.cms` only after a
successful complete snapshot. It removes an old report at startup, exits 1 on
invalid input, missing tables, timeouts or more than 10,000 rows per collection,
and emits no raw database errors or connection values. The encrypted report is mode 0600;
stdout contains only success metadata, with no rows or financial counts. The temporary plaintext is private and deleted after encryption. Financial identifiers and recipient IDs are retained
for joins; names, emails, request payloads and credentials are not exported.

Reports are encrypted with OpenSSL CMS (AES-256-GCM and RSA-OAEP-SHA256)
before upload, including in public repositories. Only the public recipient
certificate goes to Actions. Keep the private key in the private audit workspace.
Decrypt locally with:

```sh
umask 077
openssl cms -decrypt -inform DER -in original-offer-audit-report.cms \
  -recip recipient.pem -inkey recipient.key -out report.json
```

Actions retains the encrypted report for seven days. Missing or failed artifacts mean
unavailable evidence, never zero records. Join by offer ID, invoice ID and reward
key; verify recipient, credits, expiry, terminal state and one receipt per paid
invoice before retiring recovery. A clean report does not disable late callbacks.

Run the PostgreSQL boundary tests against an isolated loopback database named
`offer_audit_test_…` with `TEST_DATABASE_URL` and:

```sh
python3 ops/original-offer-audit/test_audit.py
```
