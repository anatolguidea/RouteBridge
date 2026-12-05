FROM python:3.13.18-slim@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y --with-new-pkgs --no-install-recommends upgrade \
    && rm -rf /var/lib/apt/lists/*
COPY optimizer/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY optimizer/server.py optimizer/solver.py ./
USER 10001:10001
EXPOSE 8090
ENTRYPOINT ["python","server.py"]
