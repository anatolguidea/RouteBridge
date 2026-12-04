FROM python:3.13.13-slim@sha256:aa938a849bcb82dce8f49480f056ab82bf5c1c3ebc294f0430f37b6820e7f286
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
COPY optimizer/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY optimizer/server.py optimizer/solver.py ./
USER 10001:10001
EXPOSE 8090
ENTRYPOINT ["python","server.py"]
