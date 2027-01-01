FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

# Optional heavy deps: telethon (telegram real mode) + matrix client uses stdlib urllib.
# matrix-nio is optional; MVP client uses stdlib. Install telethon for real Telegram.
RUN pip install --no-cache-dir telethon==1.36.0 cryptography >/dev/null 2>&1 || pip install --no-cache-dir cryptography telethon

COPY . /app

# Data volume
VOLUME ["/var/lib/hydra-bridge", "/etc/hydra-bridge"]

EXPOSE 8790

CMD ["python3", "/app/bridge_service.py"]