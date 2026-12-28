package dev.rackly.ssh

import kotlin.random.Random

/** Демо-сервер: правдоподобные цифры и ответы, чтобы посмотреть приложение без настоящего сервера. */
object Demo {
    private val started = System.currentTimeMillis() / 1000
    private var cpu = 22.0
    private var memUsedGb = 3.1
    private var rx = 180_000.0
    private var tx = 60_000.0
    private var rxTotal = 48_000_000_000L
    private var txTotal = 9_500_000_000L

    private fun walk(v: Double, step: Double, min: Double, max: Double) =
        (v + Random.nextDouble(-step, step)).coerceIn(min, max)

    @Synchronized
    fun stats(): Stats {
        val now = System.currentTimeMillis() / 1000
        cpu = walk(cpu, 9.0, 3.0, 96.0)
        memUsedGb = walk(memUsedGb, 0.15, 1.8, 6.9)
        rx = walk(rx, 120_000.0, 2_000.0, 2_500_000.0)
        tx = walk(tx, 60_000.0, 1_000.0, 900_000.0)
        rxTotal += rx.toLong() * 2
        txTotal += tx.toLong() * 2
        val gb = 1024L * 1024 * 1024
        return Stats(
            hostname = "demo-node-1",
            os = "Ubuntu 24.04.1 LTS",
            kernel = "6.8.0-49-generic",
            cores = 4,
            uptimeSec = 12 * 86400 + 3 * 3600 + (now - started),
            serverTime = now,
            cpu = cpu,
            load = listOf(cpu / 25, cpu / 30, cpu / 35),
            memTotal = 8 * gb,
            memAvailable = ((8 - memUsedGb) * gb).toLong(),
            swapTotal = 2 * gb,
            swapFree = 2 * gb - 120L * 1024 * 1024,
            disks = listOf(
                Disk("/", "/dev/sda1", 80 * gb, 31 * gb, 45 * gb),
                Disk("/var/lib/docker", "/dev/sdb1", 200 * gb, 168 * gb, 22 * gb),
            ),
            net = listOf(
                NetIface("eth0", rxTotal, txTotal, rx, tx),
                NetIface("wg0", rxTotal / 20, txTotal / 10, rx / 15, tx / 8),
            ),
            procs = listOf(
                Proc("1312", "dockerd", cpu / 3, 4.2),
                Proc("2201", "postgres", cpu / 5, 9.8),
                Proc("877", "nginx", 1.3, 0.6),
                Proc("3055", "node", 0.9, 6.1),
                Proc("1", "systemd", 0.1, 0.2),
            ),
            wg = WgState.Ok(
                listOf(
                    WgIface(
                        "wg0", "kP3mD7wQx2LZ8bYcN5tJv0aRsUe9fGhKiWo4yTpMqE=", "51820",
                        listOf(
                            WgPeer("Xh7Lq2Rk9mBv4NcT1sYwZp8aDf3gJe6uKo0iQlHnMb=", "93.184.12.7:41522", "10.8.0.2/32", now - 40, 1_200_000_000, 310_000_000),
                            WgPeer("Ab9Zx3Cv7Bn1Mq5Lk2Jh8Gf4Ds6Ap0Oi9Uy3Tr7EwQ=", "178.62.4.19:51820", "10.8.0.3/32", now - 1500, 54_000_000, 12_000_000),
                            WgPeer("Pq1Ow2Ie3Ur4Yt5Ta6Sd7Fg8Hj9Kl0Zx1Cv2Bn3Mm=", "(none)", "10.8.0.4/32", 0, 0, 0),
                        ),
                    ),
                ),
            ),
        )
    }

    fun exec(command: String): ExecResult {
        val c = command.lowercase()
        val out = when {
            c.startsWith("find ") || "\nfind " in c || "-iname" in c -> "f /home/demo/notes.txt\nd /home/demo/app\nf /home/demo/app/docker-compose.yml\nf /etc/nginx/nginx.conf"
            "ps -a --format" in c -> listOf(
                """{"ID":"a1b2c3","Names":"web","Image":"nginx:alpine","State":"running","Status":"Up 3 days"}""",
                """{"ID":"d4e5f6","Names":"postgres","Image":"postgres:16","State":"running","Status":"Up 3 days (healthy)"}""",
                """{"ID":"g7h8i9","Names":"worker","Image":"app/worker:1.4","State":"restarting","Status":"Restarting (1) 5 seconds ago"}""",
                """{"ID":"j1k2l3","Names":"backup","Image":"restic/restic","State":"exited","Status":"Exited (1) 2 hours ago"}""",
            ).joinToString("\n")
            "list-units --type=service" in c -> """
                cron.service loaded active running Regular background program processing daemon
                docker.service loaded active running Docker Application Container Engine
                nginx.service loaded active running A high performance web server
                postgresql.service loaded active exited PostgreSQL RDBMS
                backup.service loaded failed failed Nightly backup
                ssh.service loaded active running OpenBSD Secure Shell server
                wg-quick@wg0.service loaded active exited WireGuard via wg-quick(8) for wg0
                bluetooth.service loaded inactive dead Bluetooth service
            """.trimIndent()
            "get pods -a -o json" in c -> """{"items":[
                {"metadata":{"namespace":"default","name":"web-7d9f8c6b5-x2k4p"},"status":{"phase":"Running","containerStatuses":[{"ready":true,"restartCount":0,"state":{"running":{}}}]}},
                {"metadata":{"namespace":"default","name":"worker-5c7b9d8f4-zt6rw"},"status":{"phase":"Running","containerStatuses":[{"ready":false,"restartCount":7,"state":{"waiting":{"reason":"CrashLoopBackOff"}}}]}},
                {"metadata":{"namespace":"monitoring","name":"grafana-6f8b7c9d5-q4w2e"},"status":{"phase":"Running","containerStatuses":[{"ready":true,"restartCount":0,"state":{"running":{}}}]}},
                {"metadata":{"namespace":"kube-system","name":"coredns-76f75df574-9xk2l"},"status":{"phase":"Running","containerStatuses":[{"ready":true,"restartCount":1,"state":{"running":{}}}]}}
            ]}"""
            " logs " in c || "journalctl -u" in c -> """
                2026-12-13T14:02:11Z INFO  started
                2026-12-13T14:05:40Z WARN  slow query took 812ms
                2026-12-13T14:07:03Z ERROR connection reset by peer
                2026-12-13T14:07:04Z INFO  reconnected
            """.trimIndent()
            "systemctl status" in c -> "● демо.service — пример\n     Active: active (running) since Sun 2026-12-13 14:02:11 UTC; 3h ago"
            " restart " in c || " stop " in c || " start " in c || "delete pod" in c -> "(демо) готово"
            "kubectl get pods" in c ->
                """
                NAMESPACE     NAME                          READY   STATUS    RESTARTS   AGE
                default       web-7d9f8c6b5-x2k4p           1/1     Running   0          3d
                default       web-7d9f8c6b5-m8n2q           1/1     Running   1          3d
                default       worker-5c7b9d8f4-zt6rw        1/1     Running   0          26h
                monitoring    grafana-6f8b7c9d5-q4w2e       1/1     Running   0          9d
                kube-system   coredns-76f75df574-9xk2l      1/1     Running   0          12d
                """.trimIndent()
            "kubectl get nodes" in c ->
                """
                NAME          STATUS   ROLES           AGE   VERSION
                demo-node-1   Ready    control-plane   12d   v1.31.2
                demo-node-2   Ready    <none>          12d   v1.31.2
                """.trimIndent()
            "kubectl logs" in c || "docker logs" in c ->
                """
                2026-12-13T14:02:11Z INFO  server started on :8080
                2026-12-13T14:02:12Z INFO  connected to postgres
                2026-12-13T14:05:40Z WARN  slow query took 812ms
                2026-12-13T14:07:03Z INFO  GET /api/health 200 2ms
                """.trimIndent()
            "docker ps" in c ->
                """
                NAMES       STATUS
                web         Up 3 days
                postgres    Up 3 days (healthy)
                grafana     Up 9 days
                """.trimIndent()
            "uptime" in c -> " 14:07:21 up 12 days,  3:11,  1 user,  load average: 0.84, 0.71, 0.66"
            "free" in c ->
                """
                               total        used        free      shared  buff/cache   available
                Mem:           7.8Gi       3.1Gi       1.2Gi        41Mi       3.5Gi       4.6Gi
                Swap:          2.0Gi       120Mi       1.9Gi
                """.trimIndent()
            "df" in c ->
                """
                Filesystem      Size  Used Avail Use% Mounted on
                /dev/sda1        80G   31G   45G  41% /
                /dev/sdb1       200G  168G   22G  89% /var/lib/docker
                """.trimIndent()
            "systemctl --failed" in c -> "  UNIT LOAD ACTIVE SUB DESCRIPTION\n0 loaded units listed."
            else -> "demo$ $command\n(демо-режим: команда принята, но на настоящем сервере ничего не выполнялось)"
        }
        return ExecResult(out, "", 0)
    }
}
