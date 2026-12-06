# The Python rail peer, on the Python client copied by docker/prepare.sh.
FROM python:3.12-slim
WORKDIR /app
RUN pip install --no-cache-dir "cryptography>=42,<47"
COPY docker/build/agentspaces-python /app/agentspaces-python
COPY docker/build/rail_peer.py /app/rail_peer.py
ENV AGENTSPACES_PYTHON=/app/agentspaces-python PYTHONUNBUFFERED=1
ENTRYPOINT ["python", "/app/rail_peer.py"]
