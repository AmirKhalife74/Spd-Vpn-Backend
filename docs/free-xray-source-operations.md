# Free Xray source operations

The source master approval and collection, probing and publication switches are independent. Configured collection/probing switches do not override a pending, paused or withdrawn source. Publication still requires source approval, its publication switch, unexpired profiles and current passing health results. Review evidence is preserved without modification.

The collector checks approvals/settings every 30 seconds. Probe claims rotate across feeds using persisted completed checks and active leases, preventing an earlier large feed from draining before later feeds. Previously healthy revisions retain priority. Feed polling intervals are persisted per source and survive restarts. Authenticated, same-origin, CSRF-protected `POST /admin/api/free-xray/sources/{id}/fetch` queues a bounded manual request; it honors the same approval, collection and interval gates and returns 202, or 409/429 when ineligible/busy. It does not bypass source limits.

The Free panel supports Persian and English, refreshes source cards every ten seconds and preserves unfinished source forms. Accepted/rejected counts describe the last completed collection. Queued counts describe due, unleased probe work. Qualified counts require current successful health checks. Published counts describe the same diverse shortlist exposed by the public v2 API, so they can be smaller than qualified counts. Empty publication is explicitly visible.

Schema 7 adds collection status and last accepted counts. Before deployment, snapshot the catalog and retain its encryption key in protected deployment configuration. An older schema-6 binary cannot open schema 7: rollback must either disable the Free runtime by omitting `FREE_XRAY_DATABASE_PATH` (retaining the catalog untouched), or restore the quiesced Free catalog snapshot after stopping its writer. Never restore Premium/operations data over new writes just to roll back Free collection.

Verification:

```sh
./gradlew --offline --max-workers=2 test :prober:test buildFatJar
npm ci --ignore-scripts
npm test
npx playwright install chromium
npm run test:free-xray-ui
```

For an installed Chrome, set `SPD_BROWSER_EXECUTABLE` instead of downloading Chromium. UI screenshots default to `/tmp/spd-free-xray-admin-screenshots`; use `SPD_SCREENSHOTS_DIR` to override. The UI contract test uses only an isolated loopback fixture and never accesses production subscriptions or credentials.
