# C21.2 Dev, version code 36

Development-only forward update of C21.1, not the separate C22 customer candidate.
Only change besides build/label metadata is the verified browser idle session patch: deliberate
foreground use renews the existing idle timeout; passive refresh does not; cap is eight hours.

The playback, media/playlist storage, app ID, and Windows bridge continue unchanged.
The same Android Web account menu explicitly starts the exact localhost listener on
127.0.0.1:8083, normally reached at http://127.0.0.1:8083/ on the existing Windows bridge.
App update stops the old process. After install, launch the player and start the listener again
using the existing Android menu; neither the ADB forward nor the Windows port need to be changed.
Existing process-local sessions are not carried across process restart; normal login remains.
No auto-start, new LAN exposure, or auth bypass. Never install over the test box from this branch
without coordinating the device run. The C22 customer candidate is not changed by this branch.
