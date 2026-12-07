# Contributing

Use JDK 17 and Android SDK Platform 36 with Build Tools 36.0.0. Run the commands in the [README](README.md). Include focused tests for changes to backup integrity, account lifetime, retention, and restore transactions. Automated tests use synthetic fixtures and run without a Dropbox App Key.

Keep app-specific models in the sample or host adapter. Include provider behavior changes and migration considerations in the pull request. Do not copy consuming applications' proprietary source or fixtures into this library. Use original synthetic examples.

Release preparation and external publishing require separate authorization. See the [publishing guide](documentation/PUBLISHING.md).
