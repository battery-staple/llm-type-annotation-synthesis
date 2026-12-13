# Application execution safety

Agents must never run the full application without first obtaining explicit
confirmation from the user that no other application runs are active, including
on the host or in other containers. Concurrent runs may corrupt the shared
database. This requirement also applies when launching the full application for
testing, debugging, or verification.

Agents must also never read from or write to the SQLite database unless it is
explicitly confirmed that no pipeline is currently running (on the host or in
other containers), as concurrent access can cause database corruption.
