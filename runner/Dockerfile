FROM python:3.12-slim

# The image is the sandbox. No model weights. SANDBOX_TOKEN must be passed at run time (openssl rand -hex 32);
# without it every authenticated route answers 401. Publish the port on loopback only: -p 127.0.0.1:8787:8787. Gradle home is a volume so the daemon stays warm.
ENV GRADLE_USER_HOME=/opt/gradle-home \
    SANDBOX_WORK=/opt/workspaces \
    SANDBOX_PORT=8787 \
    PYTHONDONTWRITEBYTECODE=1

RUN apt-get update && apt-get install -y --no-install-recommends git ripgrep \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir fastapi uvicorn \
    && mkdir -p /opt/gradle-home /opt/workspaces
WORKDIR /opt/sandbox
COPY hot_sandbox_server.py /opt/sandbox/hot_sandbox_server.py

EXPOSE 8787
CMD ["uvicorn", "hot_sandbox_server:app", "--host", "0.0.0.0", "--port", "8787"]
