# One image for every Java role of the desk; the role is the command (approvals, rail, replica, caller).
# docker/prepare.sh fills docker/build first.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY docker/build/app.jar /app/app.jar
COPY docker/build/lib /app/lib
ENTRYPOINT ["java", "-cp", "/app/app.jar:/app/lib/*", "ai.badmonkey.agentspaces.examples.springai.desk.DeskRoles"]
