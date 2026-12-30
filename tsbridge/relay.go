package tsbridge

import (
	"io"
	"net"
	"sync"
)

// Each direction owns its buffer until the copy completes. Most connections
// have a userspace TCP endpoint where kernel-to-kernel splice is not possible.
var relayBuffers = sync.Pool{New: func() any { return new([32 * 1024]byte) }}

func copyStream(dst io.Writer, src io.Reader) (int64, error) {
	buf := relayBuffers.Get().(*[32 * 1024]byte)
	defer relayBuffers.Put(buf)
	// Hide TCPConn.ReadFrom/WriteTo: on a userspace peer their generic
	// fallback allocates a new buffer and ignores the one passed to CopyBuffer.
	return io.CopyBuffer(struct{ io.Writer }{dst}, struct{ io.Reader }{src}, buf[:])
}

// Preserve a remote reply after the caller has finished sending its request.
// On failure unblock the other direction, including a blocked Write.
func relayTCP(local, remote net.Conn) {
	_, localTCP := local.(*net.TCPConn)
	_, remoteTCP := remote.(*net.TCPConn)
	pump := func(dst, src net.Conn) {
		var err error
		if localTCP && remoteTCP {
			_, err = io.Copy(dst, src)
		} else {
			_, err = copyStream(dst, src)
		}
		if half, ok := dst.(interface{ CloseWrite() error }); ok && err == nil && half.CloseWrite() == nil {
			return
		}
		local.Close()
		remote.Close()
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		pump(remote, local)
	}()
	pump(local, remote)
	<-done
}
