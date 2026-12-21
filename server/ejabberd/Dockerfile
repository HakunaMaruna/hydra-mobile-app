# Hydra ejabberd image: stock ejabberd/ecs + prebuilt Hydra modules.
#
# Modules are compiled in CI (build-server-modules.yml, OTP 27, ejabberd 26.09
# headers) and published as the "ejabberd-beams" artifact. This image only
# installs those .beam files; it never compiles Erlang on the server.
#
# Build (from repo root, after downloading the ejabberd-beams artifact into
# ./beams):
#   docker build -f server/ejabberd/Dockerfile -t hydra-ejabberd:26.09 .
#
# Runtime: mount config/certs/database the same way as production
# (ejabberd/ecs:latest). Config is intentionally NOT baked into the image.
# Example (matches prod layout):
#   docker run -d --name haligali-ejabberd \
#     -v /opt/ejabberd/ejabberd-conf:/home/ejabberd/conf \
#     -v /opt/ejabberd/ejabberd-database:/home/ejabberd/database \
#     -v /opt/ejabberd/ejabberd-logs:/home/ejabberd/logs \
#     -v /opt/haligali/ejabberd/ejabberd-pgsql.yml:/opt/ejabberd/conf/ejabberd.yml \
#     hydra-ejabberd:26.09

ARG EJABBERD_TAG=26.09
FROM ejabberd/ecs:${EJABBERD_TAG}

# CI artifact is unpacked into ./beams (see build-server-modules.yml).
ARG BEAMS_DIR=beams
COPY ${BEAMS_DIR}/*.beam /tmp/hg-beams/

# Install into the versioned ebin directory shipped by the image
# (e.g. /home/ejabberd/lib/ejabberd-26.09/ebin or ejabberd-26.9.0/ebin).
# Fail loudly if the target cannot be located.
USER root
RUN set -eux; \
    ebin="$(ls -d /home/ejabberd/lib/ejabberd-*/ebin 2>/dev/null | head -1)"; \
    test -n "$ebin"; \
    install -o ejabberd -g ejabberd -m 0644 /tmp/hg-beams/*.beam "$ebin/"; \
    rm -rf /tmp/hg-beams; \
    ls -la "$ebin"/mod_hg_*.beam "$ebin"/hg_room_events_json.beam
USER ejabberd
