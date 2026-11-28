.PHONY: frontend-build frontend-test go-test vet test build

frontend-build:
	npm --prefix server/frontend ci --no-audit --no-fund
	npm --prefix server/frontend run build

frontend-test:
	npm --prefix server/frontend ci --no-audit --no-fund
	npm --prefix server/frontend test

go-test: frontend-build
	cd server && go test -count=1 ./...

vet: frontend-build
	cd server && go vet ./...

test: frontend-test go-test vet

build: frontend-build
	cd server && CGO_ENABLED=0 go build -trimpath -buildvcs=false -o ../filehub .
