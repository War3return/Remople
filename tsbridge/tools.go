//go:build tools

// gomobile bind 가 쓰는 패키지를 go.mod 에 남겨 두기 위한 파일 (빌드에는 들어가지 않는다).
package tools

import _ "golang.org/x/mobile/bind"
