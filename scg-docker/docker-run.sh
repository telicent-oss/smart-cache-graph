#!/bin/bash

# Consolidated script for building and running Docker containers for Smart Cache Graph

# Acquire the current directory in case we are running from project root or the local directory
CURRENT_DIR=$(dirname $0)

# Function for getting version number from the repo pom file
function get_version() {
  local version=$(mvn -q -f pom.xml -Dexec.executable=echo -Dexec.args="\${$1}" --non-recursive exec:exec)
  echo "$version"
}

# Fetch the project version
PROJECT_VERSION=$(get_version project.version)
if [[ -z "$PROJECT_VERSION" ]]; then
    echo "Error: Could not extract version information from POM file"
    exit 1
fi

# The image is assembled from scg-docker/target, so build the project first (mvn install -DskipTests)
if [[ ! -d "${CURRENT_DIR}/target/dependency" ]]; then
    echo "Error: ${CURRENT_DIR}/target/dependency not found, build the project first"
    exit 1
fi

IMAGE_TAG="smart-cache-graph:${PROJECT_VERSION}"

# Build the Docker image
docker build --build-arg PROJECT_VERSION="${PROJECT_VERSION}" \
             --no-cache \
             -t $IMAGE_TAG -f ${CURRENT_DIR}/Dockerfile ${CURRENT_DIR}/..

# Remove any existing container with the same name
EXISTING_CONTAINER=$(docker ps -a -q -f name=smart-cache-graph-container)
if [ -n "$EXISTING_CONTAINER" ]; then
    docker stop smart-cache-graph-container 2>/dev/null
    docker rm smart-cache-graph-container 2>/dev/null
fi

# Check if $@ is empty and set it to a default value (in memory database with a /ds dataset)
ARGS="$@"
if [[ -z "$ARGS" ]]; then
    ARGS="--mem /ds"
fi

# Prepare the mount directory for logs, databases, and config
MNT_DIR=$(pwd)/${CURRENT_DIR}/mnt

# Run the Docker container, mapping port 3030, setting the necessary environment variables
# If the DOCKER_RUN_OPTS environment variable is set then this can be used to inject additional arguments to the
# docker run command e.g. set/change environment variables
docker run -d \
    -e JAVA_OPTIONS="-Xmx2048m -Xms2048m" \
    -e JWKS_URL="disabled" \
    -e ENABLE_LABELS_QUERY="true" \
    -p 3030:3030 \
    -v "$MNT_DIR/logs:/fuseki/logs"      \
    -v "$MNT_DIR/databases:/fuseki/databases" \
    -v "$MNT_DIR/config:/fuseki/config"  \
    $DOCKER_RUN_OPTS \
    --name smart-cache-graph-container \
    $IMAGE_TAG $ARGS