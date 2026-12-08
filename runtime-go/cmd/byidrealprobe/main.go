// byidrealprobe：跨进程验证 IDEA 进程内真实树 executor 的 byId 服务端。
//
// 与 IDEA 测试 ByIdCrossProcessTest 配套：
//   1. 本探针创建反向环 arena，打印 ARENA_READY；
//   2. 等 IDEA 在 arena 上启动 ByIdServerService（读 ready 信号文件）；
//   3. 从 Snapshot 读真实 nodeId（root + 其孩子），经反向环发纯整数命令；
//   4. 断言 IDEA 真实树返回的结构与 Snapshot 一致：
//      getChildrenById(rootNodeId) 含孩子 nodeId；getParentById(child) == rootNodeId；
//      getContainingFileById(child) == rootNodeId。
//
// 用法：byidrealprobe -arena <path> -snapshot <path> -ready <signal-file>
package main

import (
	"flag"
	"fmt"
	"io/ioutil"
	"os"
	"time"

	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
)

func readSnapshot(path string) (*snapshot.SnapshotHeader, []*snapshot.NodeRecord, error) {
	data, err := ioutil.ReadFile(path)
	if err != nil {
		return nil, nil, err
	}
	h, err := snapshot.DecodeHeader(data[:snapshot.HeaderSize])
	if err != nil {
		return nil, nil, err
	}
	nodes := make([]*snapshot.NodeRecord, 0, h.NodeTableCount)
	for i := uint64(0); i < h.NodeTableCount; i++ {
		off := h.NodeTableOffset + i*uint64(snapshot.NodeRecordSize)
		n, err := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if err != nil {
			return nil, nil, err
		}
		nodes = append(nodes, n)
	}
	return h, nodes, nil
}

func main() {
	arena := flag.String("arena", "/dev/shm/rpsi-byid-real", "arena path")
	snapPath := flag.String("snapshot", "", "snapshot file to read nodeIds from")
	readyFile := flag.String("ready", "", "signal file: wait until it exists before sending")
	flag.Parse()

	h, nodes, err := readSnapshot(*snapPath)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read snapshot:", err)
		os.Exit(2)
	}
	root := nodes[h.RootNodeIndex]
	rootNodeID := root.NodeID
	// root 的第一个孩子（紧凑数组下标 = firstChildIndex）。
	childIdx := root.FirstChildIndex
	if childIdx >= uint64(len(nodes)) {
		fmt.Fprintln(os.Stderr, "root has no child")
		os.Exit(2)
	}
	childNodeID := nodes[childIdx].NodeID

	w, err := shm.CreateArenaWithById(*arena, 2, 1<<16, 1<<14)
	if err != nil {
		fmt.Fprintln(os.Stderr, "create arena:", err)
		os.Exit(2)
	}
	defer w.Close()
	fmt.Println("ARENA_READY", *arena)

	// 等 IDEA server 启动信号（最多 10s）。
	if *readyFile != "" {
		deadline := time.Now().Add(10 * time.Second)
		for {
			if _, err := os.Stat(*readyFile); err == nil {
				break
			}
			if time.Now().After(deadline) {
				fmt.Fprintln(os.Stderr, "timeout waiting for server ready signal")
				os.Exit(3)
			}
			time.Sleep(20 * time.Millisecond)
		}
	}

	client, err := semantic.NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 5*time.Second)
	if err != nil {
		fmt.Fprintln(os.Stderr, "new client:", err)
		os.Exit(2)
	}

	ok := 0
	total := 0
	check := func(name string, gotIDs []uint64, want uint64) {
		total++
		if len(gotIDs) > 0 && gotIDs[0] == want {
			ok++
			fmt.Printf("OK   %s -> %d\n", name, gotIDs[0])
		} else {
			fmt.Printf("FAIL %s -> got=%v want=%d\n", name, gotIDs, want)
		}
	}

	// 1. getParentById(childNodeId) == rootNodeID
	_, p, err := client.Call(semantic.OpGetParentById, childNodeID)
	if err != nil {
		fmt.Fprintln(os.Stderr, "call parent:", err)
	} else {
		check("getParentById(child)", p, rootNodeID)
	}
	// 2. getContainingFileById(childNodeId) == rootNodeID
	_, f, err := client.Call(semantic.OpGetContainingFileById, childNodeID)
	if err != nil {
		fmt.Fprintln(os.Stderr, "call containingFile:", err)
	} else {
		check("getContainingFileById(child)", f, rootNodeID)
	}
	// 3. getChildrenById(rootNodeID) 含 childNodeID
	_, kids, err := client.Call(semantic.OpGetChildrenById, rootNodeID)
	total++
	found := false
	for _, k := range kids {
		if k == childNodeID {
			found = true
			break
		}
	}
	if found {
		ok++
		fmt.Printf("OK   getChildrenById(root) contains child=%d (count=%d)\n", childNodeID, len(kids))
	} else {
		fmt.Printf("FAIL getChildrenById(root) missing child=%d (count=%d)\n", childNodeID, len(kids))
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "call children:", err)
	}

	// 校验返回 id 都是 Snapshot 里真实存在的 nodeId（非 0..n-1 index）。
	total++
	allNodeIDs := make(map[uint64]bool, len(nodes))
	for _, n := range nodes {
		allNodeIDs[n.NodeID] = true
	}
	allValid := true
	for _, id := range append(append([]uint64{}, p...), f...) {
		if id != semantic.ByIdNull && !allNodeIDs[id] {
			allValid = false
		}
	}
	if allValid {
		ok++
		fmt.Println("OK   returned ids are Snapshot nodeIds")
	} else {
		fmt.Println("FAIL returned ids are not Snapshot nodeIds")
	}

	// 5. getElementTypeIdById(root) == TypeFile(1)（硬切后根是 TYPE_FILE=1）
	_, et, err := client.Call(semantic.OpGetElementTypeById, rootNodeID)
	total++
	if err == nil && len(et) > 0 && et[0] == 1 {
		ok++
		fmt.Printf("OK   getElementTypeIdById(root) -> %d\n", et[0])
	} else {
		fmt.Printf("FAIL getElementTypeIdById(root) -> got=%v err=%v want=1\n", et, err)
	}

	// 6. getTextRangeById(root) -> [start, end]，start>=0 且 end>start
	_, rg, err := client.Call(semantic.OpGetTextRangeById, rootNodeID)
	total++
	if err == nil && len(rg) >= 2 && rg[0] <= rg[1] {
		ok++
		fmt.Printf("OK   getTextRangeById(root) -> [%d,%d]\n", rg[0], rg[1])
	} else {
		fmt.Printf("FAIL getTextRangeById(root) -> got=%v err=%v\n", rg, err)
	}

	fmt.Printf("RESULT %d/%d\n", ok, total)
	if ok != total {
		os.Exit(1)
	}
}
