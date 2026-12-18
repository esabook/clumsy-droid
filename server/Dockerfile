FROM python:3.13-alpine
WORKDIR /app
COPY usage_server.py .
RUN adduser -D -u 10001 clumsy && mkdir /data && chown clumsy /data
USER clumsy
ENV DATA_DIR=/data HOST=0.0.0.0 PORT=8080
VOLUME /data
EXPOSE 8080
CMD ["python", "usage_server.py"]
