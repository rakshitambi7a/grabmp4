.PHONY: build install logs test keystore apk-size clean

build:
	./scripts/build.sh

install:
	./scripts/install.sh

logs:
	./scripts/logs.sh

test:
	./scripts/test.sh

keystore:
	./scripts/ensure-keystore.sh

apk-size:
	@ls -lh app/build/outputs/apk/release/app-release.apk

clean:
	./gradlew clean
