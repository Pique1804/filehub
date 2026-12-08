.PHONY: frontend-deps frontend-build frontend-test go-test vet python-test test build android-check

GRADLE_BIN ?= gradle

frontend-deps:
	npm --prefix server/frontend ci --no-audit --no-fund

frontend-build: frontend-deps
	npm --prefix server/frontend run build

frontend-test: frontend-deps
	npm --prefix server/frontend test

go-test: frontend-build
	cd server && go test -count=1 ./...

vet: frontend-build
	cd server && go vet ./...

python-test:
	python3 -m unittest discover -s server/distribution/prebuilt -p 'test_*.py'
	python3 -m unittest discover -s server/host-storage -p 'test_*.py'
	python3 -m unittest discover -s server/scripts -p 'test_*.py'
	python3 -m unittest -v server/test_original_backup.py

test: frontend-test go-test vet python-test

build: frontend-build
	cd server && CGO_ENABLED=0 go build -trimpath -buildvcs=false -o ../filehub .

android-check:
	cd android && "$(GRADLE_BIN)" --no-daemon --max-workers=1 -PfilehubUnsigned=true :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
