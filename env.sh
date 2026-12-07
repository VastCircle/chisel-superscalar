ROOT_DIR="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
export NOOP_HOME=${NOOP_HOME:-$ROOT_DIR}
export NEMU_HOME=${NEMU_HOME:-$ROOT_DIR/../xs-env/NEMU}
if [ -z "${REF_SO:-}" ] || [ ! -f "$REF_SO" ]; then
  export REF_SO="$NEMU_HOME/build-shared/riscv64-nemu-interpreter-so"
fi
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH=$JAVA_HOME/bin:$PATH
export AM_HOME=${AM_HOME:-$ROOT_DIR/abstract-machine}

