# Agent report 26: build-engineer, 14-F1 (app-owned `/tmp` volume in the services image, 14-INC-01)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed.

**STATUS:** COMPLETE.

- **`docker/services/Dockerfile`** (the only file changed): before `USER 10001:10001`, a comment plus:
  - `RUN mkdir -p /tmp && chown 10001:10001 /tmp && chmod 0700 /tmp`
  - `VOLUME ["/tmp"]`
  
  The rest of the image is unchanged, and no directory is world-writable.
- **`sbt dockerLocal`:** EXIT 0 (52 s). `verifyServicesAssembly` passes. The image is `scholarchain-services:local`, sha256 `b64c6fd384d4…`.
- **Fargate-like local check:**
  - **Command:** a fresh named Docker volume at `/tmp`, run with `--read-only --user 10001:10001`.
  - **Output:**
    ```
    uid=10001(scholarchain) gid=10001(scholarchain) groups=10001(scholarchain)
    drwx------ 3 scholarchain scholarchain 4096 Nov 10 09:26 /tmp
    WRITE_OK
    ```
  - The image config shows `{"/tmp":{}}`.
  - The volume was initialised from the image's `/tmp` (owner 10001, mode 0700). Per the AWS ECS docs, Fargate does the same; the orchestrator verified that, but Fargate itself was not tested.
- **Not run:** a native snappy load inside the image. The image is a JRE, so the Java source launcher is missing, and there is no suitable main class. The write test is the proxy. A real SNAPPY decode in the image is incident follow-up F5.
- **Risk:** if Fargate does not copy the permissions as documented, S9 fails the same way again. The fallback is option (a2), `/app/tmp`, which also needs infra-engineer.
- The guard refused one combined command (`unknown-cwd-target`) before it executed. It was split into separate commands.
