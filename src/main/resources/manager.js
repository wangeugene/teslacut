"use strict";

const $ = id => document.getElementById(id);
const chosen = new Map();
const expanded = new Set();
let state, firstOpen = true, busy = false;
const config = fetch("/api/uploads/config").then(response => response.json()).then(async options => {
  if (options.enabled) {
    const data = await request("/api/reports");
    $("mode").textContent = data.mock ? "Mock Mode" : "Live reporting";
    $("mode").classList.toggle("live", !data.mock);
    applySnapshot(data);
    watchUploads();
  }
  return options;
});

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function control(text, handler, style = "link", disabled = false) {
  const node = element("button", text, style);
  node.type = "button";
  node.disabled = disabled;
  node.onclick = handler;
  return node;
}

function warn(message = "") {
  $("queue-error").hidden = !message;
  $("queue-error").textContent = message;
}

async function request(url, body) {
  const response = await fetch(url, body ? {
    method: "POST",
    headers: {"Content-Type":"application/json", "X-TeslaCut-Session":(await config).session},
    body: JSON.stringify(body)
  } : {});
  if (!response.ok) throw new Error((await response.text()) || "Could not reach the upload manager.");
  return response.json();
}

function applySnapshot(data) {
  if (state && state.version > data.version) return;
  state = data;
  updateUploadCounts(data.reports);
  if (!$("manager").hidden) renderJobs();
}

// Both tabs use the same stream. An upload must not interrupt playback in the browser.
function watchUploads() {
  const stream = new EventSource("/api/uploads/events");
  stream.onmessage = async event => {
    if (Number(event.data) === state?.version) return;
    try { applySnapshot(await request("/api/reports")); }
    catch (error) { warn(error.message); }
  };
  stream.onerror = () => warn("Live updates disconnected. Reconnecting…");
  stream.onopen = () => {
    if ($("queue-error").textContent.startsWith("Live updates")) warn();
  };
}

async function command(url, body = {}) {
  if (busy) return;
  warn();
  busy = true;
  try {
    applySnapshot(await request(url, body));
  } catch (error) {
    warn(error.message);
    try { applySnapshot(await request("/api/reports")); } catch {}
  } finally {
    busy = false;
  }
}

function switchView(manager) {
  $("manager").hidden = !manager;
  for (const id of ["columns", "status", "path"]) $(id).hidden = manager;
  $("manage-tab").setAttribute("aria-pressed", String(manager));
  $("browse-tab").setAttribute("aria-pressed", String(!manager));
}

function editSelection(id) {
  switchView(false);
  $("filters").querySelector('[data-filter="all"]').click();
  const bucket = buckets.find(bucket => bucket.events.some(event => event.id === id));
  if (bucket) {
    activeColumn = "events";
    selectBucket(bucket.name, bucket.events.find(event => event.id === id).name);
  }
}

async function openManager(focusId) {
  switchView(true);
  previewEl.querySelector("video")?.pause();
  try {
    const options = await config;
    if (!options.enabled) {
      $("empty-manager").hidden = false;
      $("empty-manager").textContent = "Start TeslaCut with --mock-reporting to test uploads locally, or configure a private adapter.";
      return;
    }
    await Promise.all(buckets.flatMap(bucket => bucket.events.map(event => event.saving)));
    if ($("manager").hidden) return;
    if (focusId) {
      expanded.clear();
      expanded.add(focusId);
    }
    await command("/api/uploads/prepare");
    if (!state || $("manager").hidden) return;
    if (firstOpen && !focusId && state.reports.length) {
      expanded.add(state.reports[0].id);
      renderJobs();
    }
    firstOpen = false;
    if (focusId) {
      const job = $("job-" + focusId);
      if (job) job.scrollIntoView({block:"start"});
      else warn("This event needs three verified photos and a matching MP4 before it can appear here.");
    }
  } catch (error) { warn(error.message); }
}

$("manage-tab").onclick = () => openManager();
$("browse-tab").onclick = () => {
  switchView(false);
  renderPreview();
};

const target = row => ({id:row.id, revision:row.revision});
const pending = row => !row.position && row.submission === "open" && !failed(row) && !uncertain(row) &&
  row.files.some(file => file.status === "pending");
const failed = row => !row.position && row.files.some(file => file.status === "failed");
const uncertain = row => row.files.some(file => file.status === "unknown");
const uploaded = row => row.files.every(file => file.status === "uploaded");
const eventText = row => row.draft.eventTimestamp.replace("T", " ").split(".")[0];
const timeText = photo => photo.recordingTime.split("T")[1].split(".")[0];
const media = (row,i) => mediaUrl(row.path + "/report/" + row.files[i].hash + (i === 3 ? ".mp4" : ".jpg"));

function upload(rows, retry = false) {
  if (!rows.length || busy) return;
  const single = retry && rows.length === 1;
  const url = single ? "/api/uploads/" + rows[0].id + "/retry" : retry ? "/api/uploads/retry" : "/api/uploads/queue";
  const prefix = state.mock ? "Mock Mode · no data will leave this computer." : "Destination: " + state.info.name;
  const note = rows.some(uncertain) ? "The previous outcome is unknown. Confirm you verified the file was not received.\n" : "";
  const files = rows.reduce((sum,row) => sum + row.files.filter(file => file.status !== "uploaded").length, 0);
  const list = rows.map(row => row.path).join("\n");
  if (confirm(prefix + "\n\n" + note + "Upload " + files + " remaining files for these events?\n" +
      list + "\n\nEach report still requires a separate Submit action.")) {
    command(url, {reports:rows.map(target), approved:true});
  }
}

$("enqueue").onclick = () => upload(state.reports.filter(row => chosen.has(row.id)));
$("retry-all").onclick = () => upload(state.reports.filter(failed), true);
$("pause").onclick = () => command("/api/uploads/" + (state.paused ? "resume" : "pause"));
$("select-all").onchange = event => {
  chosen.clear();
  if (event.target.checked) for (const row of state.reports.filter(pending)) chosen.set(row.id,row.revision);
  renderJobs();
};

function photos(row, reference, choose) {
  const gallery = element("div", null, "photos");
  row.draft.photos.forEach((photo,index) => {
    const shot = element(choose ? "label" : "div", null, "shot" + (index === reference ? " reference" : ""));
    const image = element("img");
    image.alt = "JPEG " + (index+1);
    image.src = media(row,index);
    shot.append(image);
    if (choose) {
      const radio = element("input");
      radio.type = "radio";
      radio.checked = index === reference;
      radio.name = "reference";
      radio.onchange = () => {
        gallery.querySelector(".reference")?.classList.remove("reference");
        shot.classList.add("reference");
        choose(index);
      };
      shot.append(radio, " ");
    }
    shot.append(timeText(photo));
    gallery.append(shot);
  });
  return gallery;
}

function details(row) {
  const wrap = element("div", null, "details");
  const summary = element("div", null, "summary");
  const list = element("dl");
  for (const [name,value] of [["Plate", row.fields.plate], ["Location",row.fields.address],
      ["Violation",state.info.violations[row.fields.violation]]]) {
    list.append(element("dt",name), element("dd",value || "—"));
  }
  const links = element("div", null, "buttons");
  const video = element("a", "View MP4 ↗");
  video.href = media(row,3);
  video.target = "_blank";
  video.rel = "noopener";
  links.append(control("Review details ↗", () => review(row,false)), video);
  if (!row.position && row.submission === "open") links.append(control("Edit Selection", () => editSelection(row.id)));
  summary.append(list,links);
  wrap.append(photos(row,row.fields.reference), summary);
  return wrap;
}

function actionButton(row) {
  if (row.submission === "submitted") return element("span","Submitted","resource uploaded");
  if (row.submission === "unknown") return element("span","Verify","resource unknown");
  if (row.submission === "submitting") return element("span","Submitting","resource uploading");
  if (failed(row) || uncertain(row)) return control(uncertain(row) ? "Check & retry" : "Retry", () => upload([row],true),"retry");
  if (uploaded(row) && !row.complete) return control("Review", () => review(row,false),"retry");
  return control("Submit", () => review(row,true), "primary", !uploaded(row) || !!row.position);
}

function renderJobs() {
  const rows = state.reports;
  const files = rows.flatMap(row => row.files);
  const done = files.filter(f => f.status === "uploaded").length;
  const running = rows.some(row => row.position);
  const active = files.some(f => f.status === "uploading");
  $("running").textContent = state.broken ? "Queue stopped" : state.paused ? active ? "Pausing" : "Paused" : running ? "Queue running" : "Queue idle";
  $("running").classList.toggle("active", !!running && !state.paused);
  $("counts").textContent = done + " of " + files.length + " files uploaded";
  $("bar").max = files.length || 1;
  $("bar").value = done;
  $("percent").textContent = Math.round(done * 100 / (files.length || 1)) + "%";
  $("pause").textContent = state.paused ? "▷ Resume" : "Ⅱ Pause queue";
  $("pause").disabled = !running && !state.paused;
  $("retry-all").disabled = !rows.some(failed);
  for (const [id,revision] of chosen) {
    if (!rows.some(row => row.id === id && row.revision === revision && pending(row))) chosen.delete(id);
  }
  const eligible = rows.filter(pending).length;
  $("select-all").checked = eligible > 0 && chosen.size === eligible;
  $("select-all").indeterminate = chosen.size > 0 && chosen.size < eligible;
  $("select-all").disabled = !eligible;
  $("enqueue").disabled = !chosen.size;
  $("enqueue").textContent = "↑ Upload selected" + (chosen.size ? " (" + chosen.size + ")" : "");
  $("empty-manager").hidden = !!rows.length;
  $("empty-manager").textContent = "Select exactly three photos in the Evidence Browser. Events also need a matching MP4.";
  $("excluded").hidden = !state.unavailable.length;
  $("excluded").textContent = "Missing or mismatched evidence. Review these events in the Evidence Browser — " + state.unavailable.join(", ");
  if (state.broken) warn("Queue stopped. Verify disk access and restart TeslaCut.");
  const content = document.createDocumentFragment();
  const labels = {pending:"Not uploaded", uploading:"Uploading", uploaded:"Uploaded", failed:"Failed", unknown:"Check outcome"};
  for (const row of rows) {
    const open = expanded.has(row.id);
    const tr = element("tr",null,open ? "expanded" : "");
    tr.id = "job-" + row.id;
    const box = element("input");
    box.type = "checkbox";
    box.setAttribute("aria-label","Select " + row.path);
    box.checked = chosen.has(row.id);
    box.disabled = !pending(row);
    box.onchange = () => {
      if (box.checked) chosen.set(row.id,row.revision);
      else chosen.delete(row.id);
      renderJobs();
    };
    tr.insertCell().append(box);
    const cell = tr.insertCell();
    const toggle = control(eventText(row), () => {
      if (open) expanded.delete(row.id);
      else expanded.add(row.id);
      renderJobs();
    }, "disclose");
    toggle.title = row.path;
    toggle.setAttribute("aria-expanded", String(open));
    cell.append(toggle);
    if (row.error) cell.append(element("small",row.error,"error"));
    else if (row.position && !row.files.some(f => f.status === "uploading")) cell.append(element("small","Queued"));
    for (const file of row.files) {
      const status = element("span",labels[file.status],"resource " + file.status);
      status.title = file.attempts + " attempts";
      tr.insertCell().append(status);
    }
    tr.insertCell().append(actionButton(row));
    content.append(tr);
    if (open) {
      const detail = element("tr",null,"detail");
      const body = detail.insertCell();
      body.colSpan = 7;
      body.append(details(row));
      content.append(detail);
    }
  }
  $("jobs").replaceChildren(content);
}

function review(row, submit) {
  const dialog = $("review");
  const editable = !submit && !row.position && row.submission === "open";
  const fields = {...row.fields};
  const title = element("h2", submit ? "Confirm submission" : "Report details");
  title.id = "review-title";
  const intro = element("div", (state.mock ? "Mock Mode · No external requests" : state.info.name) + " · " + row.path);
  const message = element("p", "", "error");
  message.role = "alert";
  const time = element("p");
  const inputs = {};
  function reference(index) {
    fields.reference = index;
    time.textContent = "Incident time · " + row.draft.photos[index].recordingTime.replace("T"," ").split(".")[0];
  }
  reference(fields.reference);
  const gallery = photos(row, fields.reference, editable ? index => {
    reference(index);
    inputs.plate.value = inputs.plateType.value = "";
    message.textContent = "Reference changed. Verify the plate again.";
  } : null);
  const evidence = element("div",null,"review-evidence");
  const clip = element("video");
  clip.src = media(row,3);
  clip.controls = true;
  clip.preload = "metadata";
  evidence.append(gallery,clip);
  const grid = element("div",null,"fields");
  function field(key,label,options) {
    const wrap = element("label",label);
    const node = element(options ? "select" : key === "description" ? "textarea" : "input");
    if (options) {
      node.add(new Option("Select…",""));
      for (const [code,text] of Object.entries(options)) node.add(new Option(text,code));
    }
    if (key === "description" || key === "address") wrap.className = "full";
    node.value = fields[key];
    node.disabled = !editable;
    node.name = key;
    inputs[key] = node;
    wrap.append(node);
    grid.append(wrap);
  }
  field("plate","License plate");
  field("plateType","Plate type",state.info.plates);
  field("latitude","Latitude");
  field("longitude","Longitude");
  field("address","Address");
  field("violation","Violation",state.info.violations);
  field("description","Description (optional)");
  function readFields() {
    for (const [key,node] of Object.entries(inputs)) fields[key] = node.value.trim();
    return fields;
  }
  const buttons = element("div",null,"buttons");
  const actions = element("div",null,"actions");
  const close = control(editable || submit ? "Cancel" : "Close", () => dialog.close(),"secondary");
  actions.append(close);
  async function perform(op) {
    const lookup = op === "ocr" || op === "geocode";
    readFields();
    if (lookup) {
      const detail = op === "ocr" ? "JPEG " + (fields.reference + 1) + " to " + state.info.ocr
          : "coordinates (" + fields.latitude + ", " + fields.longitude + ") to " + state.info.geocoder;
      if (!confirm(state.mock ? "Simulate this lookup locally? " + detail : "Send " + detail + "?")) return;
    }
    const controls = [...dialog.querySelectorAll("button,input,textarea,select")].filter(node => !node.disabled);
    controls.forEach(node => node.disabled = true);
    message.className = "hint";
    message.textContent = lookup ? "Looking up…" : "Working…";
    try {
      const result = await request("/api/reports/" + row.id + "/" + op,
          {reports:[target(row)], fields, approved:lookup || submit});
      if (lookup) {
        for (const [key,value] of Object.entries(result)) inputs[key].value = value;
        message.textContent = "Check these results before saving.";
      } else {
        applySnapshot(result);
        dialog.close();
      }
    } catch (error) {
      message.className = "error";
      message.textContent = error.message;
    }
    finally { controls.forEach(node => node.disabled = false); }
  }
  if (editable) {
    buttons.append(control("Recognize plate", () => perform("ocr"),"secondary"));
    if (!["off","none"].includes(state.info.geocoder)) {
      buttons.append(control("Resolve address", () => perform("geocode"),"secondary"));
    }
    actions.append(control("Save details", () => perform("details"), "primary"));
  }
  if (submit) {
    actions.append(control(state.mock ? "Simulate submission" : "Confirm & submit", () => perform("submit"), "primary"));
  }
  dialog.replaceChildren(title,intro,evidence,time,grid,buttons,message,actions);
  dialog.oncancel = event => { if (close.disabled) event.preventDefault(); };
  dialog.onclose = () => { clip.pause(); dialog.replaceChildren(); };
  dialog.showModal();
}
