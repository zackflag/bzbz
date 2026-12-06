FROM python:3.12-slim

WORKDIR /app
COPY apk_manifest.py server.py ./
COPY web ./web

ENV BZBZ_HOST=0.0.0.0 \
    BZBZ_PORT=8181 \
    BZBZ_DATA_DIR=/app/data \
    BZBZ_PUBLIC_BASE_URL=http://47.100.78.241:8181

EXPOSE 8181
VOLUME ["/app/data"]
CMD ["python3", "/app/server.py"]
