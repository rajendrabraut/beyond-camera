# Security

The image-quality change adds no permissions, dependencies, network access, storage locations or exported components.
Merge frames are written to the app's private cache and deleted after use, on failure and on cancellation.

| Area | State |
|---|---|
| Release build offline | CI rejects `INTERNET` / `ACCESS_NETWORK_STATE` |
| Diagnostics build | Uploads captures only after pairing; it is a separate app ID. Not changed or audited here |
| Dependency vulnerability scan | Not run |
