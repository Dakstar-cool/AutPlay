# End-to-end tests

The [Android pairing harness](../../scripts/m5b_profile_pairing_e2e.py) runs a disposable Sona API and PostgreSQL database with a side-by-side Android installation. In 1.1.6 the device checks enrollment, sync, reconnecting from stored credentials, recovery after a fixture HTTP 503, room photo sharing and revocation. The one-time invitation travels over the loopback ADB connection.

The [Wave room guide](../../docs/development/WAVE_ROOMS.md) lists playback and guest-access tests. The [1.1.6 plan](../../docs/design/explorations/AutPlay_1.1.6_Plan.md) records device observations and their network routes.
