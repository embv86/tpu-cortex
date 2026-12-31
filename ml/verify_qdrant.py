import argparse
from contextlib import closing
from uuid import uuid4

from qdrant_client import QdrantClient, models


def verify(host, port, grpc_port):
    collection = f"cortex_smoke_{uuid4().hex}"
    with closing(QdrantClient(host=host, port=port, grpc_port=grpc_port, timeout=10)) as rest:
        rest.create_collection(
            collection, vectors_config=models.VectorParams(size=3, distance=models.Distance.COSINE)
        )
        try:
            rest.upsert(collection, [models.PointStruct(id=1, vector=[1.0, 0.0, 0.0])], wait=True)
            for prefer_grpc in (False, True):
                with closing(QdrantClient(
                    host=host, port=port, grpc_port=grpc_port, prefer_grpc=prefer_grpc, timeout=10
                )) as client:
                    points = client.query_points(collection, query=[1.0, 0.0, 0.0], limit=1).points
                    if len(points) != 1 or points[0].id != 1 or points[0].score < 0.99:
                        raise RuntimeError(f"Unexpected search result (gRPC={prefer_grpc}): {points}")
        finally:
            rest.delete_collection(collection)
    print("Qdrant vector search passed over REST and gRPC.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=6333)
    parser.add_argument("--grpc-port", type=int, default=6334)
    args = parser.parse_args()
    verify(args.host, args.port, args.grpc_port)
