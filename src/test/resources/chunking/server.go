package server

import "fmt"

// Server answers requests.
type Server struct {
	name   string
	routes map[string]string
}

type Handler interface {
	Handle(path string) error
}

// NewServer builds a server. Braces in comments: {
func NewServer(name string) *Server {
	return &Server{name: name, routes: map[string]string{}}
}

func (s Server) Name() string {
	return fmt.Sprintf("{%s}", s.name)
}

func (s *Server) Route(path string) string {
	open := '{'
	raw := `a } b
{ c`
	return string(open) + raw + path
}

func Map[T any, U any](xs []T, f func(T) U) []U {
	out := make([]U, 0, len(xs))
	for _, x := range xs {
		out = append(out, f(x))
	}
	return out
}
