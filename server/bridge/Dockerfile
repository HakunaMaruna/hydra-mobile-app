FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends openssh-client && rm -rf /var/lib/apt/lists/*

# Optional heavy deps: telethon (telegram real mode). Matrix client uses stdlib.
RUN pip install --no-cache-dir telethon==1.36.0 cryptography >/dev/null 2>&1 || pip install --no-cache-dir cryptography telethon

COPY . /app

# Data volume
VOLUME ["/var/lib/hydra-bridge", "/etc/hydra-bridge"]

EXPOSE 8790

CMD ["python3", "/app/bridge_service.py"]