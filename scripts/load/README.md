# Load Generator for Alarm Testing

`load.sh` puts CPU, memory or disk load on the nodes of an M-CMP Infra so that an alarm
(trigger) policy crosses its threshold and sends notifications. It runs on the M-CMP server,
reads each node's public IP and SSH key from CB-Tumblebug, and runs `stress-ng` or fills the
disk on the node over SSH. No SSH key has to be copied by hand.

`load.sh` prints its usage and messages in Korean, and `load_en.sh` is the same script in
English. The examples below use `load.sh`; `load_en.sh` takes the same commands.

## Prerequisites

- An M-CMP server deployed with mc-admin-cli, where the `mc-infra-manager` (CB-Tumblebug)
  container runs. The script reads the CB-Tumblebug API account from that container, so the
  user running it needs Docker access (it falls back to `sudo docker`).
- `curl` and `python3` on the M-CMP server.
- Infra nodes with a public IP and `apt` (Ubuntu). `stress-ng` is installed on the node at the
  first `cpu` or `mem` run if it is missing.

## Usage

Copy `load.sh` (or `load_en.sh`) to the M-CMP server and run it there.

```sh
./load.sh list                          # nodes of the Infra (node ID, public IP, status)
./load.sh cpu  <node|all> [sec=300]     # CPU load at 100%
./load.sh mem  <node|all> [sec=300]     # memory load up to 90% used
./load.sh disk <node|all> [sec=300]     # fill the root filesystem up to 92%
./load.sh status <node|all>             # CPU, memory and disk usage and running load
./load.sh stop <node|all>               # stop the load and remove the fill file
./load.sh ssh <node>                    # open an SSH session on the node
```

`<node>` is a node ID from `./load.sh list`. The load stops by itself after the given seconds:
`stress-ng` exits and the disk fill file (`/var/tmp/mcmp-load.fill`) is removed.

| Variable | Default | Meaning |
|----------|---------|---------|
| `NS` | `default` | CB-Tumblebug namespace (the Project ID in the web console) |
| `INFRA` | the only Infra in `NS` | Infra ID, required when the namespace has more than one Infra |
| `MEM_PERCENT` | `90` | target memory usage of `mem` |
| `DISK_PERCENT` | `92` | target disk usage of `disk` |
| `TB_CONTAINER` | `mc-infra-manager` | container to read the CB-Tumblebug API account from |
| `TB_URL` | `http://localhost:1323/tumblebug` | CB-Tumblebug API address |
| `TB_USER`, `TB_PASS` | read from `TB_CONTAINER` | CB-Tumblebug API account, when the container cannot be read |

## Example: CPU Alarm

1. In **Monitorings > Alert**, create a trigger policy with Resource `CPU`, a Critical
   threshold of `90`, Hold Duration `1m`, and the target node.
2. Put CPU load on that node for five minutes.

   ```sh
   ./load.sh cpu aws-ng-1 300
   ./load.sh status aws-ng-1        # cpu 100%  mem ...
   ```

3. In **Monitorings > Monitoring**, the node's CPU Used stays above 90%. After the hold
   duration the alarm fires and appears in **Notification History**.
4. Stop the load when done, or let it end after 300 seconds.

   ```sh
   ./load.sh stop aws-ng-1
   ```

For a memory or disk alarm, use `mem` or `disk` and set `MEM_PERCENT` or `DISK_PERCENT` above
the threshold of the policy, for example `MEM_PERCENT=95 ./load.sh mem aws-ng-1 300`.
