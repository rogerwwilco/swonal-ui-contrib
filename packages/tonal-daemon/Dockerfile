FROM python:3.12-slim

WORKDIR /app

COPY pyproject.toml config.example.yaml ./
COPY src ./src
COPY swolectl ./swolectl

RUN pip install --no-cache-dir .

ENV MOCK_TONAL=true
# Explicit simulator-only bind; compose publishes this on host loopback.
ENV MOCK_DAEMON_HOST=0.0.0.0
ENV DAEMON_PORT=8765

EXPOSE 8765

CMD ["python", "-m", "src.main", "--mock"]
