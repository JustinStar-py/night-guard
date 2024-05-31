const fs = require('fs');
const path = require('path');

// Folder where the videos are stored
const videosFolder = './quran';
const descriptions = [
   '🫀  سیم ثانیه وقتتو بیشتر نمیگیره ها :)',
   '🌱 یاعلی استارتشو بزن',
   '',
   '',
   '',
   '',
   '',
   '✨ آرامشه ها :D',
   '🌌 عجب حاجی عجب',
   ''
]


function sortVideos() {
  fs.readdir(videosFolder, (err, files) => {
    if (err) {
      return console.log('Unable to scan directory: ' + err);
    }
  
    // Filter video files if needed (this example assumes all files are videos)
    // For example, if you only want mp4 files, you could do:
    // files = files.filter(file => path.extname(file).toLowerCase() === '.mp4');
     
    // Create an array of objects
    let videosArray = files.map(fileName => {
      return {
        name: fileName,
        path: path.join(videosFolder, fileName),
        description: descriptions[Math.floor(Math.random() * descriptions.length)], // Placeholder for the actual description
      };
    });
  
    // Convert the array to a JSON string
    let jsonContent = JSON.stringify(videosArray, null, 2);
  
    // Write the JSON to a file
    fs.writeFile('query.json', jsonContent, 'utf8', (err) => {
      if (err) {
        console.log('An error occurred while writing JSON to file.');
        return console.log(err);
      }
  
      console.log('JSON file has been saved.');
    });
  });
}

function changeDescriptions() {
  fs.readFile('query.json', 'utf8', (err, data) => {
    if (err) {
      console.error(err);
      return;
    }

    const videosArray = JSON.parse(data);
    videosArray.forEach(video => {
      video.description = descriptions[Math.floor(Math.random() * descriptions.length)];
    });

    fs.writeFile('query.json', JSON.stringify(videosArray, null, 2), 'utf8', (err) => {
      if (err) {
        console.error(err);
        return;
      }
    })

    console.log('Descriptions have been changed.');
  });
}

