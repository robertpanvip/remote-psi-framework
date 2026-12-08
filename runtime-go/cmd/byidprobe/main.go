// byidprobe：跨进程验证「Go 通过反向 SPSC 环调 Java 的 getXxxById」。
//
// 用法：byidprobe -arena <path>
// 让 Java ByIdServerProbe 先打开同一 arena 并 start()，本程序创建 arena 后发命令，
// 打印从 Java 收到的 id。全程只有 uint64 id 过环。
package main

import (
	"flag"
	"fmt"
	"os"
	"time"

	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/shm"
)

func main() {
	arena := flag.String("arena", "/dev/shm/rpsi-byid-probe", "arena path")
	flag.Parse()

	// 注意：本探针创建 arena；Java server 需在创建后打开。
	// 为避免竞态，调用方脚本应先让本进程创建 arena（--create-wait），
	// 再起 Java，再发命令。这里用简单握手：创建后 sleep 由参数给出。
	waitMs := 0
	fmt.Sscanf(os.Getenv("BYID_PROBE_WAIT_MS"), "%d", &waitMs)

	w, err := shm.CreateArenaWithById(*arena, 2, 1<<16, 1<<14)
	if err != nil {
		fmt.Fprintln(os.Stderr, "create arena:", err)
		os.Exit(1)
	}
	defer w.Close()

	fmt.Printf("ARENA_READY %s\n", *arena)
	if waitMs > 0 {
		time.Sleep(time.Duration(waitMs) * time.Millisecond)
	}

	client, err := semantic.NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 5*time.Second)
	if err != nil {
		fmt.Fprintln(os.Stderr, "new client:", err)
		os.Exit(1)
	}

	// 约定 Java 探针里的假注册表：resolve(4)=6, parent(4)=6, children(0)=[1,6,11]
	checks := []struct {
		name string
		op   semantic.ByIdOp
		args []uint64
		want []uint64
	}{
		{"getParentById(4)", semantic.OpGetParentById, []uint64{4}, []uint64{6}},
		{"resolveById(4)", semantic.OpResolveById, []uint64{4}, []uint64{6}},
		{"getChildrenById(0)", semantic.OpGetChildrenById, []uint64{0}, []uint64{1, 6, 11}},
	}
	ok := 0
	for _, c := range checks {
		status, ids, err := client.Call(c.op, c.args...)
		if err != nil {
			fmt.Printf("FAIL %s: %v\n", c.name, err)
			continue
		}
		good := status == 0 && len(ids) == len(c.want)
		if good {
			for i := range ids {
				if ids[i] != c.want[i] {
					good = false
					break
				}
			}
		}
		if good {
			ok++
			fmt.Printf("OK   %s -> %v\n", c.name, ids)
		} else {
			fmt.Printf("FAIL %s -> status=%d ids=%v want=%v\n", c.name, status, ids, c.want)
		}
	}
	fmt.Printf("RESULT %d/%d\n", ok, len(checks))
	if ok != len(checks) {
		os.Exit(1)
	}
}
