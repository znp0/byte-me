"""Use the same local MySQL instance throughout a benchmark run."""


def command(*args, port=3306):
    # Keep Ubuntu/Kaggle's root socket authentication on the standard port.
    # A nonstandard port must use TCP; --port alone can still select a socket.
    connection = [] if port == 3306 else ["--protocol=TCP", "--host=127.0.0.1", f"--port={port}"]
    return ["mysql", *connection, *args]
