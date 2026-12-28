Database setup

The schema is managed by Flyway migrations in
src/main/resources/db/migration (consolidated V1 baseline plus
ALTER-only scripts, issue #59). No seed data runs there.

Rich demo seed data is dev-profile only, in
src/main/resources/db/migration-dev. See docs/DEV_SEED.md for how to
run, verify and reset it, and for existing-database handling.
