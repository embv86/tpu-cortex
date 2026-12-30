"""Prepare Buildx inputs from the modules in the current checkout."""

import json
import os
import shutil
from pathlib import Path


def spring_target(module):
    jars = list((Path("backend") / module / "target").glob("*.jar"))
    if len(jars) != 1:
        raise SystemExit(f"{module}: expected one executable JAR from Maven, found {jars}")

    context = Path(".ci-build") / module
    context.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(jars[0], context / "application.jar")
    shutil.copyfile("infra/ci/SpringBoot.Dockerfile", context / "Dockerfile")
    return {"context": context.as_posix()}


def main():
    targets = {}
    resources = []
    image_names = {}

    demo = Path("backend/k8s/demo-services.yaml")
    demo_modules = ("payment-service", "order-service")
    if demo.is_file() and all((Path("backend") / module / "src/main").is_dir() for module in demo_modules):
        for module in demo_modules:
            targets[module] = spring_target(module)
            image_names[module] = f"cortex/{module}"
        resources.append(demo)

    if Path("backend/gateway/src/main").is_dir():
        targets["gateway"] = spring_target("gateway")
        image_names["gateway"] = "cortex/gateway"
        resources.append(Path("infra/ci/gateway.yaml"))

    routing = Path("ml/routing")
    if (routing / "Dockerfile").is_file():
        targets["ml-routing"] = {"context": routing.as_posix()}
        image_names["ml-routing"] = "cortex/ml-routing"
        resources.append(routing / "ci-deployment.yaml")

    if not Path("backend/pom.xml").is_file():
        print("No backend/pom.xml in this commit.")
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            print(f"present={str(bool(targets)).lower()}", file=output)
    if not targets:
        print("No modules with container configuration in this commit.")
        return

    repo = os.environ["GITHUB_REPOSITORY"].lower()
    commit = os.environ["GITHUB_SHA"]
    images = []
    for service, target in targets.items():
        image = f"ghcr.io/{repo}/{service}"
        images.append({"name": image_names[service], "newName": image, "newTag": commit})
        target.update(
            tags=[f"{image}:{commit}"],
            labels={"org.opencontainers.image.revision": commit,
                    "org.opencontainers.image.source": f"https://github.com/{repo}"},
            **{"cache-from": [f"type=gha,scope={service}"],
               "cache-to": [f"type=gha,scope={service},mode=max"]},
        )

    build = Path(".ci-build")
    build.mkdir(exist_ok=True)
    (build / "bake.json").write_text(json.dumps({
        "group": {"default": {"targets": list(targets)}},
        "target": targets,
    }, indent=2), encoding="utf-8")

    overlay = build / "smoke"
    overlay.mkdir(exist_ok=True)
    for resource in resources:
        shutil.copyfile(resource, overlay / resource.name)
    (overlay / "kustomization.yaml").write_text(json.dumps({
        "apiVersion": "kustomize.config.k8s.io/v1beta1",
        "kind": "Kustomization",
        "namespace": "cortex-ci",
        "resources": [resource.name for resource in resources],
        "images": images,
    }, indent=2), encoding="utf-8")

    results = Path("ci-results")
    results.mkdir(exist_ok=True)
    (results / "images.txt").write_text(
        "".join(f"{target['tags'][0]}\n" for target in targets.values()), encoding="utf-8"
    )


if __name__ == "__main__":
    main()
