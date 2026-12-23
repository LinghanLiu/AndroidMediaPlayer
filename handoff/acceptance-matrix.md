# C20.2 isolated acceptance matrix (not run on box)
Base exact C20.1 36a15811...0af6. Engine and CPU/GPU paint path are unchanged. No ADB or user content access.

Record Web 202 + actual result/play ID internally, don't log user asset names or IDs. With only synthetic assets capture composited colors and marker, not just readiness. Use independent tests with same A/B/I order and recognizable markers:
1. Manual A-video → B-video, wait for visibly advancing B marker and confirmed PLAYING, then choose I. A→B should remain hard cut. B→I should mix B's frozen marker and I's opaque detail if eligible; judge separately from HTTP success.
2. Same sequence but send I before B’s first actual output signal; hard cut is intentional. Neither stale A surface nor old I should blend.
3. Manual swaps where last committed entry is I but an old playback notice is delayed; the coordinator must not disable animation solely because I's media ID equals prior committed I. The actual outgoing generation/Surface and phase still decide.
4. Real LIST: use short enough videos on A and B, verify B appears and actually plays; after B EOF I enters genuine PLAYING and output mix, separately assess the X98K firmware's ability to retain EOF frame. SINGLE and ON_DEMAND keep existing policy; no forced next.
5. Early audio-only metadata followed by explicit current VIDEO_RENDERING_START. Correct classification, no audio-only signal substitute, matching valid current binding only. Rebind stays hard cut until a new playback generation because IJK callback has no Surface token.
6. Stop/blank/supersession and old lease release; verify optional video B crop/SAR/resolution changes without changing device display configuration.
Candidate V1StillTransition logs outgoing kind/phase, animate decision, old-video gate and backup/arm/watchdog without paths, pixels, credentials, or media IDs. Any still failure after all gates pass remains unlocated in compositor/capture, not evidence the hypothesized state bugs explain the user observation.
