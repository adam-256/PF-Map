# Cloud Wandering agent server, for hosting where Grok (or any remote agent) can reach it.
#   docker build -t cloud-wandering agent/      (with cloud-wandering-agent.jar next to this file)
#   docker run -p 8787:8787 -e CW_TOKEN=change-me -e CW_PUBLIC_URL=https://your.host -v cw:/data cloud-wandering
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY cloud-wandering-agent.jar /app/cloud-wandering-agent.jar
ENV CW_HOME=/data CW_HOST=0.0.0.0 PORT=8787
VOLUME /data
EXPOSE 8787
# Refuses to start on 0.0.0.0 without CW_TOKEN.
CMD ["java", "-Xmx768m", "-jar", "/app/cloud-wandering-agent.jar", "serve"]
